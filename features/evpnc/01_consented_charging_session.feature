# Journey EV-J2 end to end (consent gate -> wallet pre-auth -> session -> CDR -> capture -> invoice)
# Repos: COPUR/EV_PnC_Consent_contracts (openapi/consent-v1.yaml: POST /v1/grants, POST /v1/decisions/evaluate)
#        COPUR/EV_PnC_Consent_decision (DecisionController: POST /v1/decisions:evaluate  <- path differs from the contract, see README findings)
#        COPUR/EV_PNC_ocpi-emsp (PolicyHookPort), COPUR/EV_PNC_payments (PaymentSagaService; no REST API -> GAP)
#        COPUR/EV_PNC_invoicing (POST /v1/invoices/events/cdr, POST /v1/invoices/events/payment-captured, GET /v1/invoices/{paymentId})
# Topics: ev.consent.decision-logged.v1, ev.hub.authorization-decided.v1, ev.payment.payment-state-changed.v1, ev.invoice.invoice-state-changed.v1
# Builds on: EV_PnC_Consent_testkit/features/roaming_decision_gate.feature (do not duplicate its rule matrix)
# Kaneo: CON-39 (EV-J epic), CON-33 (ephemeral E2E), CON-40 (mandate/MCP)
@mvp @evpnc @EV-J2 @UC-EV-04 @UC-EV-08 @UC-EV-05 @UC-EV-09
Feature: Charge with a consented wallet
  As an EV driver with an eMSP contract
  I want my car to start charging when I plug in and be billed automatically
  So that charging is as easy as parking, within the spend limits I set

  Background:
    Given the "EVPNC" acceptance stack is running in Testcontainers
    And driver "d-1" has contract "TR-EMS-C0001" with eMAID "TR*EMS*C0001*1"
    And driver "d-1" grants consent for purpose "charging-authorisation"
    And driver "d-1" has a wallet spend cap of "1500.00" TRY per day

  @p0 @e2e @smoke @mvp-v0.1
  Scenario: Authorised session is captured and invoiced
    When the charge point requests real-time authorisation for eMAID "TR*EMS*C0001*1"
    And the session ends with a CDR of 32.5 kWh costing "390.00" TRY
    Then the authorisation decision is "ACCEPTED"
    And an event "ev.consent.decision-logged.v1" is published with CloudEvents headers
    And an event "ev.payment.payment-state-changed.v1" is published with CloudEvents headers
    And the event "ev.payment.payment-state-changed.v1" carries "state" = "CAPTURED"
    And an e-Arsiv invoice is issued for the session

  @p0 @regression @mvp-v0.2
  Scenario Outline: Session is refused when consent or limits do not allow it
    Given driver "d-1" consent state is "<consent>" and today's spend is "<spent>" TRY
    When the charge point requests real-time authorisation for eMAID "TR*EMS*C0001*1"
    Then the authorisation decision is "<decision>"
    And no wallet pre-authorisation is created

    Examples:
      | consent | spent   | decision |
      | revoked | 0.00    | BLOCKED  |
      | expired | 0.00    | BLOCKED  |
      | granted | 1450.00 | BLOCKED  |

  @p0 @e2e @mvp-v0.3
  Scenario: Failed capture releases the pre-authorisation (compensation)
    # GAP: EV_PNC_payments exposes no REST/PSP adapter yet; saga is in PaymentSagaService only
    Given the PSP declines the capture
    When the session ends with a CDR of 10.0 kWh costing "120.00" TRY
    Then the event "ev.payment.payment-state-changed.v1" carries "state" = "RELEASED"
    And no e-Arsiv invoice is issued for the session

  @p1 @regression @mvp-v0.3
  Scenario: Duplicate CDR is billed only once
    Given a CDR "CDR-1" was billed
    When CDR "CDR-1" is received again
    Then exactly one event "ev.invoice.invoice-state-changed.v1" is published for key "CDR-1"
