# TOGAF ADM iteration 1: Phase B (business rules and events) and Phase C (data and application) for the consented charging MVP.
# Repos: COPUR/EV_PnC_Consent_contracts (openapi/consent-v1.yaml, asyncapi/roaming-consent-events-v1.yaml), COPUR/EV_PnC_Consent_decision,
#        COPUR/EV_PnC_Consent_registry (ReceiptService), COPUR/EV_PNC_hub-gateway
# Topics: ev.consent.decision-logged.v1, ev.hub.authorization-decided.v1, ev.consent.grant-changed.v1, ev.consent.rights-request-changed.v1
@mvp @evpnc @EV-J2
Feature: EVPNC ADM layer rules for consent decisions and personal data
  As the EV charging product owner
  I want decision rules, events and data duties behind the MVP tested
  So that charging ships with auditable decisions and KVKK/GDPR-grade data handling

  Background:
    Given the "EVPNC" acceptance stack is running
    And driver "d-1" has contract "TR-EMS-C0001" with eMAID "TR*EMS*C0001*1"
    And driver "d-1" has granted consent for purpose "charging-authorisation"

  @adm-b @p0 @regression @mvp-v0.2 @UC-EV-04
  Scenario: Blocked charging decisions are logged as well as accepted ones
    # Rule: audit event per decision (business-choreography/evpnc.md NFRs)
    Given driver "d-1" has revoked consent for purpose "charging-authorisation"
    When the charge point requests authorisation for eMAID "TR*EMS*C0001*1"
    Then the authorisation decision is "BLOCKED"
    And an event "ev.consent.decision-logged.v1" is emitted

  @adm-b @p1 @regression @mvp-v0.2 @UC-EV-04
  Scenario: The hub authorisation decision is published for roaming
    When the charge point requests authorisation for eMAID "TR*EMS*C0001*1"
    Then an event "ev.hub.authorization-decided.v1" is emitted

  @adm-c @p0 @regression @mvp-v0.2 @UC-EV-11
  Scenario: EV consent events use the CloudEvents envelope with the mandate id
    # Headers per business-choreography/evpnc.md: ce_id, ce_type, traceparent, mandateid
    When driver "d-1" grants consent for purpose "charging-authorisation"
    Then every emitted event carries the CloudEvents attributes "ce_id,ce_type,traceparent,mandateid"

  @adm-c @p1 @regression @mvp-v0.2 @UC-EV-04
  Scenario: Contract identifiers are masked in EVPNC logs and events
    When the charge point requests authorisation for eMAID "TR*EMS*C0001*1"
    Then personal data "eMAID,contract id" is masked in logs and events

  @adm-c @p1 @regression @mvp-v0.3 @UC-EV-12
  Scenario: Erasure removes the driver's personal data but keeps the audit trail
    # EV-12 partial (Consent_registry ReceiptService); topic ev.consent.rights-request-changed.v1
    When driver "d-1" requests erasure of their personal data
    Then an event "ev.consent.rights-request-changed.v1" is emitted
    And personal data of driver "d-1" is erased while the audit trail is kept
