# Repo: COPUR/EV_PnC_Consent_contracts (POST /v1/grants, POST /v1/grants/{grantId}/revoke, GET /v1/grants/{grantId}/receipt,
#        POST /v1/propagation/dispatch, POST /v1/propagation/tasks/{taskId}/ack), COPUR/EV_PnC_Consent_registry
# Topics: ev.consent.grant-changed.v1, ev.consent.revocation-propagation.v1
# Builds on: EV_PnC_Consent_testkit/features/consent_lifecycle.feature and revocation_propagation_sla.feature (GherkinStepExecutor)
@mvp @evpnc @EV-J2 @UC-EV-11
Feature: Consent grant, revocation and propagation to roaming partners
  As an EV driver
  I want my consent decisions to reach every roaming partner quickly
  So that no partner uses my data after I revoke it

  Background:
    Given the "EVPNC" acceptance stack is running in Testcontainers
    And roaming partners "hubject,gireve" are subscribed to consent changes

  @p0 @e2e @mvp-v0.1
  Scenario: Grant produces a signed receipt
    When driver "d-1" grants consent for purpose "charging-authorisation"
    Then a signed consent receipt is available for the grant
    And an event "ev.consent.grant-changed.v1" is published with CloudEvents headers

  @p0 @e2e @mvp-v0.2
  Scenario: Revocation reaches every partner within the SLA
    Given driver "d-1" grants consent for purpose "charging-authorisation"
    When driver "d-1" revokes the consent for purpose "charging-authorisation"
    Then an event "ev.consent.revocation-propagation.v1" is published with CloudEvents headers
    And partners "hubject,gireve" acknowledge the revocation within 60 seconds

  @p0 @regression @mvp-v0.2
  Scenario: Partner that misses the SLA is escalated and retried
    Given partner "gireve" does not acknowledge revocations
    When driver "d-1" revokes the consent for purpose "charging-authorisation"
    Then the propagation task for "gireve" is retried and escalated after 60 seconds
