Feature: KVKK Art. 11 Data-Subject Rights, Multi-Source Reconciliation, and Contract Parity

  @RC-RIGHTS-001
  Scenario: Driver submits KVKK Art. 11 rights request across supported right types
    Given tenant "tr-evpnc-emsp-01" accepts KVKK Art. 11 rights requests
    When driver "drv_alpha_001" submits a rights request of type "ERASURE"
    Then the rights request is created with status "OPEN"

  @RC-RIGHTS-002
  Scenario: Rights request sets 7-day operational target and 30-day statutory KVKK deadline
    Given tenant "tr-evpnc-emsp-01" accepts KVKK Art. 11 rights requests
    When driver "drv_alpha_001" submits a rights request of type "ACCESS"
    Then the rights request targetDueAt is 7 days and legalDueAt is 30 days after creation

  @RC-RIGHTS-003
  Scenario: Resolving ERASURE or WITHDRAWAL request automatically revokes all active driver grants
    Given tenant "tr-evpnc-emsp-01" has active hub "hubject" with valid safeguard "KVKK_STANDARD_CONTRACT"
    And tenant "tr-evpnc-emsp-01" defines purpose "ROAMING_TOKEN_SYNC" with categories "TOKEN_UID"
    And driver "drv_alpha_001" has an active grant for hub "hubject" purpose "ROAMING_TOKEN_SYNC" categories "TOKEN_UID" expiring in 3600 seconds
    When driver "drv_alpha_001" submits a rights request of type "ERASURE"
    And the DPO resolves the rights request for driver "drv_alpha_001"
    Then all active grants for driver "drv_alpha_001" in tenant "tr-evpnc-emsp-01" are revoked
    And evaluating PDP for driver "drv_alpha_001" hub "hubject" purpose "ROAMING_TOKEN_SYNC" categories "TOKEN_UID" returns "DENY" with reason "GRANT_REVOKED"

  @RC-RIGHTS-004
  Scenario: Tenant isolation prevents cross-tenant visibility of rights requests
    Given tenant "tr-evpnc-emsp-01" accepts KVKK Art. 11 rights requests
    When driver "drv_alpha_001" submits a rights request of type "ACCESS"
    Then listing rights requests for tenant "tr-evpnc-emsp-02" returns 0 requests

  @RC-SRC-001
  Scenario: Multi-source consent reconciliation picks most restrictive state when e-Devlet revokes
    Given tenant "tr-evpnc-emsp-01" has active hub "hubject" with valid safeguard "KVKK_STANDARD_CONTRACT"
    And tenant "tr-evpnc-emsp-01" defines purpose "ROAMING_TOKEN_SYNC" with categories "TOKEN_UID"
    And driver "drv_alpha_001" has an active grant for hub "hubject" purpose "ROAMING_TOKEN_SYNC" categories "TOKEN_UID" expiring in 3600 seconds
    When upstream source "EDEVLET_BRIDGE" reports revocation for driver "drv_alpha_001" hub "hubject" purpose "ROAMING_TOKEN_SYNC"
    Then evaluating PDP for driver "drv_alpha_001" hub "hubject" purpose "ROAMING_TOKEN_SYNC" categories "TOKEN_UID" returns "DENY" with reason "GRANT_REVOKED"

  @RC-CON-001
  Scenario: Conformance harness validates ProblemDetails fields and contract topic parity
    Given the consent contract specification defines topics "ev.consent.grant-changed.v1,ev.consent.grant-event-logged.v1,ev.consent.decision-logged.v1"
    When RFC 9457 ProblemDetails and CloudEvents contract parity are verified
    Then all required contract schemas, topics, and CloudEvents headers match
