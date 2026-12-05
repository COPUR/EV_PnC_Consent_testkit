# Repos: COPUR/EV_PNC_hub-gateway (hub-hubject, hub-gireve), COPUR/EV_PNC_hub-contracts (OPCP/PNCP OpenAPI + AsyncAPI)
# Builds on: EV_PNC_hub-contracts/specs/hubject/acceptance/opcp-contract-provisioning.feature, gireve/acceptance/pncp-contract-certificate.feature
# Topics: ev.pnc.contract-requested.v1 (EV_PNC_docs)
# GAP: eMAID generation (ROA-29 open); EUDI binding EV-14 (CON-38 in progress)
@mvp @evpnc @EV-J1 @UC-EV-02 @UC-EV-01
Feature: Contract onboarding and Plug&Charge certificate
  As a new EV driver
  I want my contract provisioned to my car through the roaming hub
  So that the car authenticates itself when I plug in

  Background:
    Given the "EVPNC" acceptance stack is running in Testcontainers
    And vehicle "PCID-001" is registered by its OEM at the hub

  @p0 @e2e @mvp-v0.2
  Scenario: Signed contract provisions a contract certificate via the hub
    When driver "d-1" signs an eMSP contract for vehicle "PCID-001"
    Then an eMAID is generated and bound to vehicle "PCID-001"
    And an event "ev.pnc.contract-requested.v1" is published with CloudEvents headers
    And the hub confirms the contract certificate is provisioned

  @p1 @regression @mvp-v0.3
  Scenario: Contract is not provisioned before the driver signs
    When the agent requests provisioning for vehicle "PCID-001" without a signed contract
    Then the response status is 409
