# Repo: COPUR/EV_PNC_docs docs/contracts/openapi/guest-flow-v1.yaml (spec only; no runtime -> GAP)
#   GET /v1/guest/evses/{evseUid}/channel, POST /v1/guest/quotes, POST /v1/guest/preauthorizations, GET /v1/guest/receipts/{paymentId}
# Builds on: EV_PNC_docs/docs/pilot/acceptance/guest-pricing.feature
@mvp @evpnc @EV-J3 @UC-EV-07 @UC-EV-06 @gap
Feature: Guest ad-hoc charging with transparent price (AFIR)
  As a driver without a contract
  I want to see the price and pay by card or QR at the charger
  So that I can charge anywhere without signing up

  Background:
    Given the "EVPNC" acceptance stack is running in Testcontainers
    And EVSE "TR*CPO*E1" publishes an ad-hoc tariff of "12.00" TRY per kWh

  @p1 @e2e @mvp-v0.3
  Scenario: Guest sees the price, pays and gets a receipt
    When a guest requests a quote at EVSE "TR*CPO*E1"
    And the guest pre-authorises "300.00" TRY by card
    And the session ends with a CDR of 20.0 kWh costing "240.00" TRY
    Then the quote shows "12.00" TRY per kWh before charging starts
    And a guest receipt for "240.00" TRY is available

  @p1 @regression @mvp-v0.3
  Scenario: Declined guest card does not start the session
    Given the PSP declines the pre-authorisation
    When the guest pre-authorises "300.00" TRY by card
    Then the response status is 402
    And no charging session is started
