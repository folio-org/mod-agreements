package org.olf.events

import java.time.LocalDate
import java.time.format.DateTimeFormatter

import grails.testing.mixin.integration.Integration
import groovy.util.logging.Slf4j
import spock.lang.Stepwise

@Slf4j
@Integration
@Stepwise
class AgreementUpdateEventSpec extends AgreementEventBaseSpec {

  void 'PUT /erm/sas/{id} emits UPDATE event with pre- and post- snapshots'() {
    given: 'a freshly created agreement in draft'
      String originalName = "kafka-update-${System.currentTimeMillis()}".toString()
      Map postPayload = [
        name           : originalName,
        agreementStatus: 'draft',
        periods        : [[
          startDate: LocalDate.now().format(DateTimeFormatter.ISO_LOCAL_DATE),
          endDate  : LocalDate.now().plusDays(1).format(DateTimeFormatter.ISO_LOCAL_DATE)
        ]]
      ]
      def created = doPost('/erm/sas/', postPayload)
      created?.id != null

    when: 'we PUT changes to name and status'
      String newName = "${originalName}-renamed".toString()
      Map putPayload = [
        name           : newName,
        agreementStatus: 'active'
      ]
      def updated = doPut("/erm/sas/${created.id}", putPayload)

    then: 'PUT succeeded'
      updated?.id == created.id
      updated.name == newName
      updated.agreementStatus?.value == 'active'

    when: 'we consume the UPDATE event for this agreement'
      String topic = topicFor('agreement')
      Map event = pollForUpdateEvent(topic, created.id as String, 15_000L)

    then: 'envelope shape is UPDATE with both old and new snapshots'
      event != null
      event.type == 'UPDATE'
      event.tenant == tenantId
      event.eventId != null
      event.eventTs != null
      event.old != null
      event.new != null

    and: 'ids match on both sides'
      event.old.id == created.id
      event.new.id == created.id

    and: 'name diff observable (also guards same-instance-mutation gotcha)'
      event.old.name == originalName
      event.new.name == newName

    and: 'status label diff observable via agreementStatus.value'
      event.old.agreementStatus?.value == 'draft'
      event.new.agreementStatus?.value == 'active'

    and: 'items and linkedLicenses are lists on both sides'
      event.old.items instanceof List
      event.new.items instanceof List
      event.old.linkedLicenses instanceof List
      event.new.linkedLicenses instanceof List
  }

  // Regression: pre-snapshot walking lazy collections in the outer session
  // used to leave dirty state that conflicted with super.update()'s save,
  // surfacing as StaleStateException on erm_title_list at flush time when
  // the agreement had populated collections. The trigger is any PUT on
  // such an agreement — the mutating operation itself need not touch the
  // populated collections. A scalar-only PUT is the minimal reproduction.
  void 'PUT /erm/sas/{id} succeeds when the agreement has populated collections'() {
    given: 'an agreement with a populated alternateNames collection'
      String originalName = "kafka-update-collections-${System.currentTimeMillis()}".toString()
      Map postPayload = [
        name           : originalName,
        agreementStatus: 'active',
        periods        : [[
          startDate: LocalDate.now().format(DateTimeFormatter.ISO_LOCAL_DATE),
          endDate  : LocalDate.now().plusDays(1).format(DateTimeFormatter.ISO_LOCAL_DATE)
        ]],
        alternateNames : [[name: 'AliasOne'], [name: 'AliasTwo']]
      ]
      def created = doPost('/erm/sas/', postPayload)
      created?.id != null
      (created.alternateNames as List)?.size() == 2

    when: 'we PUT a scalar-only change (does not touch the collection)'
      Map putPayload = [description: 'Updated description']
      def updated = null
      Exception caught = null
      try {
        updated = doPut("/erm/sas/${created.id}", putPayload)
      } catch (Exception e) {
        caught = e
      }

    then: 'the PUT completes without a StaleStateException / optimistic-locking failure'
      caught == null
      updated?.id == created.id
      updated.description == 'Updated description'
      // Scalar-only PUT preserves the existing collection unchanged
      (updated.alternateNames as List)?.size() == 2

    when: 'we consume the UPDATE event'
      String topic = topicFor('agreement')
      Map event = pollForUpdateEvent(topic, created.id as String, 15_000L)

    then: 'a valid UPDATE event landed with the populated collection on both snapshots'
      event != null
      event.type == 'UPDATE'
      (event.old?.alternateNames as List)?.size() == 2
      (event.new?.alternateNames as List)?.size() == 2
      event.new.description == 'Updated description'
      event.old.description != 'Updated description'
  }

  void 'UPDATE snapshots make a supplementaryDocs change diffable'() {
    given: 'an agreement created without supplementary docs'
      Map postPayload = [
        name           : "kafka-update-docs-${System.currentTimeMillis()}".toString(),
        agreementStatus: 'active',
        periods        : [[
          startDate: LocalDate.now().format(DateTimeFormatter.ISO_LOCAL_DATE),
          endDate  : LocalDate.now().plusDays(1).format(DateTimeFormatter.ISO_LOCAL_DATE)
        ]]
      ]
      def created = doPost('/erm/sas/', postPayload)
      created?.id != null

    when: 'we PUT a supplementary doc onto it'
      def updated = doPut("/erm/sas/${created.id}", [
        supplementaryDocs: [[name: 'Added doc', note: 'added note']]
      ])

    then: 'the PUT succeeded'
      updated?.id == created.id

    when: 'we consume the UPDATE event'
      Map event = pollForUpdateEvent(topicFor('agreement'), created.id as String, 15_000L)

    then: 'the collection is empty on old and populated on new'
      event != null
      (event.old?.supplementaryDocs as List)?.isEmpty()
      (event.new?.supplementaryDocs as List)?.size() == 1

    and: 'the post-update read resolves the persisted doc, id included'
      event.new.supplementaryDocs[0].id != null
      event.new.supplementaryDocs[0].name == 'Added doc'
      event.new.supplementaryDocs[0].note == 'added note'
  }

  void 'UPDATE snapshots make content type changes diffable'() {
    given: 'an agreement without content types'
      def created = createAgreement('content-types')

    when: 'a content type is added and then removed'
      def added = doPut("/erm/sas/${created.id}", [agreementContentTypes: [[contentType: 'books']]])
      String contentTypeId = added.agreementContentTypes[0].id
      doPut("/erm/sas/${created.id}", [agreementContentTypes: [[id: contentTypeId, _delete: true]]])
      List<Map> events = pollForUpdateEvents(created.id as String, 2)

    then: 'each save published one event'
      events.size() == 2

    and: 'the first one shows the addition'
      events[0].old.agreementContentTypes == []
      events[0].new.agreementContentTypes.size() == 1
      events[0].new.agreementContentTypes[0].keySet() == ['id', 'contentType'] as Set
      events[0].new.agreementContentTypes[0].id == contentTypeId
      events[0].new.agreementContentTypes[0].contentType.id != null
      events[0].new.agreementContentTypes[0].contentType.value == 'books'
      events[0].new.agreementContentTypes[0].contentType.label == 'Books'

    and: 'the second one shows the removal'
      events[1].old.agreementContentTypes == events[0].new.agreementContentTypes
      events[1].new.agreementContentTypes == []
  }

  void 'UPDATE snapshots make usage data provider changes diffable'() {
    given: 'an agreement without usage data providers'
      String remoteId = UUID.randomUUID().toString()
      def created = createAgreement('usage-data-providers')

    when: 'a provider is added, its note is filled in and changed, and the provider is removed'
      def added = doPut("/erm/sas/${created.id}", [usageDataProviders: [[remoteId: remoteId]]])
      String providerId = added.usageDataProviders[0].id
      doPut("/erm/sas/${created.id}", [usageDataProviders: [[id: providerId, remoteId: remoteId, usageDataProviderNote: 'first']]])
      doPut("/erm/sas/${created.id}", [usageDataProviders: [[id: providerId, remoteId: remoteId, usageDataProviderNote: 'second']]])
      doPut("/erm/sas/${created.id}", [usageDataProviders: [[id: providerId, _delete: true]]])
      List<Map> events = pollForUpdateEvents(created.id as String, 4)

    then: 'each save published one event reflecting its change'
      Map withoutNote = [id: providerId, remoteId: remoteId, usageDataProviderNote: null]
      events.collect { it.old.usageDataProviders } == [
        [],
        [withoutNote],
        [withoutNote + [usageDataProviderNote: 'first']],
        [withoutNote + [usageDataProviderNote: 'second']]
      ]
      events.collect { it.new.usageDataProviders } == [
        [withoutNote],
        [withoutNote + [usageDataProviderNote: 'first']],
        [withoutNote + [usageDataProviderNote: 'second']],
        []
      ]
  }

  void 'UPDATE snapshots make a linked license note change diffable'() {
    given: 'an agreement with a linked license without a note'
      String remoteId = UUID.randomUUID().toString()
      def created = createAgreement('license-note', [
        linkedLicenses: [[remoteId: remoteId, status: 'controlling']]
      ])
      String linkId = created.linkedLicenses[0].id

    when: 'the note is added and then edited'
      ['first', 'second'].each { String note ->
        doPut("/erm/sas/${created.id}", [linkedLicenses: [[id: linkId, remoteId: remoteId, status: 'controlling', note: note]]])
      }
      List<Map> events = pollForUpdateEvents(created.id as String, 2)

    then: 'each save published one event with the previous and the current note'
      events.collect { it.old.linkedLicenses*.note } == [[null], ['first']]
      events.collect { it.new.linkedLicenses*.note } == [['first'], ['second']]

    and: 'nothing else about the link differs, and its empty amendment list is present'
      events.every { withoutKey(it.old.linkedLicenses[0], 'note') == withoutKey(it.new.linkedLicenses[0], 'note') }
      events.every { it.new.linkedLicenses[0].id == linkId && it.new.linkedLicenses[0].amendments == [] }
  }

  void 'UPDATE snapshots make linked license amendment changes diffable'() {
    given: 'an agreement with a linked license that has two amendments'
      String remoteId = UUID.randomUUID().toString()
      String changedAmendmentId = UUID.randomUUID().toString()
      def created = createAgreement('amendments', [
        linkedLicenses: [[
          remoteId  : remoteId,
          status    : 'controlling',
          amendments: [
            [amendmentId: changedAmendmentId, status: 'future'],
            [amendmentId: UUID.randomUUID().toString(), status: 'historical', note: 'untouched']
          ]
        ]]
      ])
      String linkId = created.linkedLicenses[0].id
      Map changed = created.linkedLicenses[0].amendments.find { it.amendmentId == changedAmendmentId }
      Map untouched = created.linkedLicenses[0].amendments.find { it.amendmentId != changedAmendmentId }

    when: 'the status is changed, then the note is filled in and changed'
      [
        [status: 'current'],
        [status: 'current', note: 'first'],
        [status: 'current', note: 'second']
      ].each { Map change ->
        doPut("/erm/sas/${created.id}", [linkedLicenses: [[
          id        : linkId,
          remoteId  : remoteId,
          status    : 'controlling',
          amendments: [
            [id: changed.id, amendmentId: changedAmendmentId] + change,
            [id: untouched.id, amendmentId: untouched.amendmentId, status: 'historical', note: 'untouched']
          ]
        ]]])
      }
      List<Map> events = pollForUpdateEvents(created.id as String, 3)
      List<Map> before = events.collect { amendment(it.old, changed.id as String) }
      List<Map> after = events.collect { amendment(it.new, changed.id as String) }

    then: 'each save published one event, and the entry keeps its id'
      events.size() == 3
      before.every { it != null }
      after.every { it != null }
      after.every { it.keySet() == ['id', 'amendmentId', 'status', 'note'] as Set }

    and: 'only the changed field differs'
      before*.status*.value == ['future', 'current', 'current']
      after*.status*.value == ['current', 'current', 'current']
      after*.status.every { it.id != null && it.label == 'Current' }
      before*.note == [null, null, 'first']
      after*.note == [null, 'first', 'second']
      before*.amendmentId.unique() == [changedAmendmentId]
      after*.amendmentId.unique() == [changedAmendmentId]

    and: 'the other amendment and the link itself are the same on both sides'
      events.every { it.new.linkedLicenses[0].amendments.size() == 2 }
      events.every { amendment(it.old, untouched.id as String) == amendment(it.new, untouched.id as String) }
      events.every { amendment(it.new, untouched.id as String).note == 'untouched' }
      events.every { withoutKey(it.old.linkedLicenses[0], 'amendments') == withoutKey(it.new.linkedLicenses[0], 'amendments') }
  }

  void 'UPDATE snapshots make an organization role note change diffable'() {
    given: 'an agreement with an organization that has a role without a note'
      def created = createAgreement('role-note', [
        orgs: [[org: [name: 'Role note org'], roles: [[role: 'content_provider']]]]
      ])
      String orgId = created.orgs[0].id
      String roleId = created.orgs[0].roles[0].id

    when: 'the note is added and then edited'
      ['first', 'second'].each { String note ->
        doPut("/erm/sas/${created.id}", [orgs: [[id: orgId, roles: [[id: roleId, role: 'content_provider', note: note]]]]])
      }
      List<Map> events = pollForUpdateEvents(created.id as String, 2)

    then: 'each save published one event with the previous and the current note'
      events.collect { it.old.orgs[0].roles*.note } == [[null], ['first']]
      events.collect { it.new.orgs[0].roles*.note } == [['first'], ['second']]

    and: 'the role keeps its id and value'
      events.every { it.old.orgs[0].roles[0].id == roleId && it.new.orgs[0].roles[0].id == roleId }
      events.every { it.old.orgs[0].roles[0].role == it.new.orgs[0].roles[0].role }
  }

  void 'An unrelated change leaves the populated collections identical in the UPDATE event'() {
    given: 'an agreement with all of these collections populated'
      def created = createAgreement('unrelated', [
        agreementContentTypes: [[contentType: 'books'], [contentType: 'journals']],
        usageDataProviders   : [
          [remoteId: UUID.randomUUID().toString(), usageDataProviderNote: 'udp note'],
          [remoteId: UUID.randomUUID().toString()]
        ],
        linkedLicenses       : [[
          remoteId  : UUID.randomUUID().toString(),
          status    : 'controlling',
          note      : 'license note',
          amendments: [
            [amendmentId: UUID.randomUUID().toString(), status: 'current', note: 'amendment note'],
            [amendmentId: UUID.randomUUID().toString(), status: 'future']
          ]
        ]],
        orgs                 : [[org: [name: 'Unrelated org'], roles: [[role: 'content_provider', note: 'role note']]]]
      ])

    when: 'only the description is changed'
      def updated = doPut("/erm/sas/${created.id}", [description: 'Updated description'])
      List<Map> events = pollForUpdateEvents(created.id as String, 1)

    then: 'the request succeeded and published one event with the new description'
      updated.description == 'Updated description'
      events.size() == 1
      events[0].old.description == null
      events[0].new.description == 'Updated description'

    and: 'the collections are populated and the same on both sides'
      events[0].new.agreementContentTypes.size() == 2
      events[0].new.usageDataProviders.size() == 2
      events[0].new.linkedLicenses[0].note == 'license note'
      events[0].new.linkedLicenses[0].amendments.size() == 2
      events[0].new.orgs[0].roles[0].note == 'role note'
      ['agreementContentTypes', 'usageDataProviders', 'linkedLicenses', 'orgs'].every {
        events[0].old[it] == events[0].new[it]
      }

    and: 'the lists are sorted by id'
      [
        events[0].new.agreementContentTypes,
        events[0].new.usageDataProviders,
        events[0].new.linkedLicenses[0].amendments
      ].every { it*.id == it*.id.toSorted() }
  }

  void 'PUT /erm/sas/{id} with invalid payload produces no UPDATE event'() {
    given: 'a freshly created agreement'
      String name = "kafka-update-bad-${System.currentTimeMillis()}".toString()
      Map postPayload = [
        name           : name,
        agreementStatus: 'active',
        periods        : [[
          startDate: LocalDate.now().format(DateTimeFormatter.ISO_LOCAL_DATE),
          endDate  : LocalDate.now().plusDays(1).format(DateTimeFormatter.ISO_LOCAL_DATE)
        ]]
      ]
      def created = doPost('/erm/sas/', postPayload)

    when: 'we snapshot the topic timestamp then PUT an invalid change (blank name)'
      String topic = topicFor('agreement')
      long snapshotTs = System.currentTimeMillis()
      boolean caught = false
      try {
        doPut("/erm/sas/${created.id}", [name: ''])
      } catch (Exception e) {
        caught = true
      }

    then: 'either the request errored or we drain the topic for a bit'
      caught || true

    when: 'we drain the topic for a few seconds'
      List<Map> events = pollForEvents(topic, Integer.MAX_VALUE, 6_000L)

    then: 'no UPDATE event for our agreement appeared after the snapshot'
      events.findAll {
        (it.eventTs as long) >= snapshotTs && it.type == 'UPDATE' && it.new?.id == created.id
      }.isEmpty()
  }

  private Map createAgreement(String label, Map extra = [:]) {
    doPost('/erm/sas/', [
      name           : "kafka-update-${label}-${System.currentTimeMillis()}".toString(),
      agreementStatus: 'active',
      periods        : [[startDate: LocalDate.now().format(DateTimeFormatter.ISO_LOCAL_DATE)]]
    ] + extra) as Map
  }

  private static Map amendment(Map snapshot, String id) {
    snapshot.linkedLicenses[0].amendments.find { it.id == id }
  }

  private static Map withoutKey(Map map, String key) {
    map.findAll { it.key != key }
  }

  /**
   * All UPDATE events of the agreement in publishing order (records are keyed by agreement id, so they share
   * a partition). Each poll drains the topic for a fixed time, so surplus events are returned too.
   */
  private List<Map> pollForUpdateEvents(String agreementId, int expected, long timeoutMs = 15_000L) {
    long deadline = System.currentTimeMillis() + timeoutMs
    List<Map> events = []
    while (events.size() < expected && System.currentTimeMillis() < deadline) {
      events = pollForEvents(topicFor('agreement'), Integer.MAX_VALUE, 6_000L)
        .findAll { it.type == 'UPDATE' && it.new?.id == agreementId }
    }
    return events
  }

  private Map pollForUpdateEvent(String topic, String agreementId, long timeoutMs) {
    long deadline = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < deadline) {
      List<Map> events = pollForEvents(topic, Integer.MAX_VALUE, 6_000L)
      Map match = events.find { it.type == 'UPDATE' && it.new?.id == agreementId }
      if (match != null) return match
    }
    return null
  }
}
