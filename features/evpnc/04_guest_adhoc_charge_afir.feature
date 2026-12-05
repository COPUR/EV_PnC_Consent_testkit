# Repo: COPUR/EV_PNC_docs docs/contracts/openapi/guest-flow-v1.yaml (spec only; no runtime -> GAP)
#   GET /v1/guest/evses/{evseUid}/channel, POST /v1/guest/quotes, POST /v1/guest/preauthorizations, GET /v1/guest/receipts/{paymentId}
# Builds on: EV_PNC_docs/docs/pilot/acceptance/guest-pricing.feature
# Steps v1.1 (STEP-CHANGES-v1.1.md)
@mvp @evpnc @EV-J3 @UC-EV-07 @UC-EV-06 @gap
Feature: Guest ad-hoc charging with transparent price (AFIR)
  As a driver without a contract
  I want to see the price and pay by card or QR at the charger
  So that I can charge anywhere without signing up

  Background:
    Given the "EVPNC" acceptance stack is running
    And EVSE "TR*CPO*E1" publishes an ad-hoc tariff of 12.00 TRY per kWh

  @p1 @e2e @mvp-v0.3
  Scenario: Guest sees the price, pays and gets a receipt
    Given a guest has requested a quote at EVSE "TR*CPO*E1"
    And the guest has pre-authorised 300.00 TRY by card
    When the session ends with a CDR of 20.0 kWh costing 240.00 TRY
    Then the quote showed 12.00 TRY per kWh before charging started
    And a guest receipt for 240.00 TRY is available

  @p1 @regression @mvp-v0.3
  Scenario: Declined guest card does not start the session
    Given the payment provider will decline the pre-authorisation
    When the guest pre-authorises 300.00 TRY by card
    Then the request is declined
    And no charging session is started
