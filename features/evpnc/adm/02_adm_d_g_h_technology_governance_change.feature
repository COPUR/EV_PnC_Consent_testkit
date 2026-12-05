# TOGAF ADM iteration 1: Phase D (technology NFRs), Phase G (contract compliance), Phase H (backward compatibility), Preliminary guardrail.
# Known G-phase finding: EV_PnC_Consent_decision serves POST /v1/decisions:evaluate while openapi/consent-v1.yaml declares POST /v1/decisions/evaluate.
@mvp @evpnc @EV-J2
Feature: EVPNC ADM technology objectives, contract compliance and change rules
  As the EV charging technology architect
  I want real-time NFRs, contract compliance and compatibility tested in CI
  So that plug-in authorisation is fast, safe and true to the consent contract

  Background:
    Given the "EVPNC" acceptance stack is running
    And driver "d-1" has contract "TR-EMS-C0001" with eMAID "TR*EMS*C0001*1"

  @adm-d @p0 @regression @mvp-v0.2 @UC-EV-04
  Scenario: Charging authorisation decisions meet the 300 ms p95 objective
    Given driver "d-1" has granted consent for purpose "charging-authorisation"
    When the "authorisation decision" operation is called 200 times
    Then the p95 response time is under 300 ms

  @adm-d @p1 @regression @mvp-v0.2 @UC-EV-04
  Scenario: The EVPNC authorisation journey is traceable and leaks no secrets
    Given driver "d-1" has granted consent for purpose "charging-authorisation"
    When the charge point requests authorisation for eMAID "TR*EMS*C0001*1"
    Then the trace of the journey carries the attributes "agent.id,consent.id"
    And no secret value appears in logs, events or responses

  @adm-g @p1 @regression @mvp-v0.1 @UC-EV-04 @gap
  Scenario: The consent decision service conforms to the consent contract
    # GAP: path mismatch /v1/decisions/evaluate (contract) vs /v1/decisions:evaluate (DecisionController); this scenario fails until fixed
    When repository "EV_PnC_Consent_decision" is verified against contract "openapi/consent-v1.yaml"
    Then every documented operation conforms to the contract
    And no undocumented operation is exposed

  @adm-g @p1 @regression @mvp-v0.2 @UC-EV-11
  Scenario: EV consent events conform to the roaming consent event contract
    Given driver "d-1" has granted consent for purpose "charging-authorisation"
    When the events emitted in the journey are validated against event contract "asyncapi/roaming-consent-events-v1.yaml" of repository "EV_PnC_Consent_contracts"
    Then every emitted event conforms to its schema

  @adm-g @p1 @regression @mvp-v0.2 @UC-EV-09 @gap
  Scenario: The EV payments service publishes an API contract
    # GAP: EV_PNC_payments has no OpenAPI or AsyncAPI file (integration-inventory.json); saga only in PaymentSagaService
    Then repository "EV_PNC_payments" publishes an API contract for "payments"

  @adm-h @p1 @regression @mvp-v0.2 @UC-EV-11
  Scenario: The consent contract stays backward compatible
    Given contract "openapi/consent-v1.yaml" of repository "EV_PnC_Consent_contracts" at its last release is the compatibility baseline
    When the candidate contract on the main branch is compared with the baseline
    Then no breaking change is reported

  @adm-prelim @p0 @regression @mvp-v0.2 @UC-EV-04
  Scenario: EV charging journeys stay inside the product family
    Given driver "d-1" has granted consent for purpose "charging-authorisation"
    When the charge point requests authorisation for eMAID "TR*EMS*C0001*1"
    Then no call leaves the "EVPNC" product family
