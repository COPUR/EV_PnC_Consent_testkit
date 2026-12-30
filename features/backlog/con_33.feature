@CON-33 @kaneo-backlog @TK-5
Feature: Live Ephemeral Namespace E2E Conformance (registry, decision, Kafka, simulator hub mocks)
  As the owner of the CON Consent testkit
  I want to execute Gherkin conformance scenarios against deployed registry, decision, Kafka, and EV_PNC_simulator hub mocks in an ephemeral Kubernetes staging namespace
  So that roaming consent lifecycle, decision gating, revocation propagation, and hub notifications are verified end-to-end before release

  @happy
  Scenario: Ephemeral namespace E2E verifies grant, receipt, PDP allow, Kafka event, simulator hub mock, and post-revocation deny
    Given an ephemeral Kubernetes staging namespace "con-e2e-run-001" with healthy registry, decision, Kafka, and EV_PNC_simulator hub mocks
    When the live ephemeral E2E runner executes the roaming consent conformance flow with idempotency key "e2e-idem-001"
    Then the consent grant is created with a signed ES256 receipt
    And the decision service returns "ALLOW" before revocation
    And Kafka topic "ev.consent.grant-changed.v1" receives a CloudEvents revocation event without raw PII
    And the EV_PNC_simulator hub mocks acknowledge revocation propagation
    And the decision service returns fail-closed "DENY" after revocation

  @negative
  Scenario: Invalid or non-ephemeral namespace configuration fails closed without partial state
    Given an ephemeral E2E configuration targeting non-ephemeral namespace "production" or an unhealthy service endpoint
    When the live ephemeral E2E runner validates and probes the target environment
    Then the run is rejected with an explicit configuration or readiness error and no consent state is written

  @idempotency
  Scenario: Re-running live ephemeral E2E with the same idempotency key does not duplicate grants or records
    Given the live ephemeral E2E flow was already executed in namespace "con-e2e-run-001" with idempotency key "e2e-idem-001"
    When the same live ephemeral E2E run is executed again with idempotency key "e2e-idem-001"
    Then the runner replays deterministically with the same grantId and no duplicate grant or revocation record is created
