@mvp @evpnc @EV-J1
Feature: Consent grant to Plug&Charge decision journey
  As an EV driver with an eMSP contract
  I want to grant consent and obtain a signed receipt before my Plug&Charge session
  So that roaming authorisation allows my charging session transparently

  Background:
    Given the EV PnC Consent local compose stack is configured from environment

  @p0 @e2e @smoke @mvp-v0.1
  Scenario: Driver grants consent and Plug&Charge session is allowed
    Given an unauthenticated evaluate call to decision service is rejected with 401
    When driver "driver-evj1-1" signs in via local OIDC issuer to obtain a Bearer JWT
    And driver "driver-evj1-1" grants consent for purpose "charging-authorisation" in registry
    Then a signed consent receipt is returned by registry
    When the charge session evaluates consent via POST /v1/decisions/evaluate
    Then the decision outcome is "ALLOW" and Plug&Charge proceeds
