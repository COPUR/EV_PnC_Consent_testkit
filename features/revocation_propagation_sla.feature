Feature: Revocation Propagation SLA (<= 15 min) and Tamper-Evident Audit

  @RC-REV-001
  Scenario: Revoking a grant increments its version to >= 2 and emits RoamingGrantRevoked
    Given tenant "tr-evpnc-emsp-01" has active hub "hubject" with valid safeguard "KVKK_STANDARD_CONTRACT"
    And tenant "tr-evpnc-emsp-01" defines purpose "ROAMING_TOKEN_SYNC" with categories "TOKEN_UID"
    And driver "drv_alpha_001" has an active grant for hub "hubject" purpose "ROAMING_TOKEN_SYNC" categories "TOKEN_UID" expiring in 3600 seconds
    When driver "drv_alpha_001" revokes the grant for hub "hubject" purpose "ROAMING_TOKEN_SYNC" with reason "USER_WITHDREW_CONSENT"
    Then the grant status is "REVOKED" with version at least 2
    And an outbox event "RoamingGrantRevoked" is queued for topic "ev.consent.grant-changed.v1"

  @RC-REV-002
  Scenario: Hub revocation propagation task meets the <= 15 minute (900s) SLA deadline
    Given tenant "tr-evpnc-emsp-01" has active hub "hubject" with valid safeguard "KVKK_STANDARD_CONTRACT"
    And tenant "tr-evpnc-emsp-01" defines purpose "ROAMING_TOKEN_SYNC" with categories "TOKEN_UID"
    And driver "drv_alpha_001" has an active grant for hub "hubject" purpose "ROAMING_TOKEN_SYNC" categories "TOKEN_UID" expiring in 3600 seconds
    When driver "drv_alpha_001" revokes the grant for hub "hubject" purpose "ROAMING_TOKEN_SYNC" with reason "USER_WITHDREW_CONSENT"
    And the conformance clock advances by 420 seconds
    And the propagation worker delivers and acknowledges the task for hub "hubject"
    Then the propagation task status is "DELIVERED" within the 900 second SLA

  @RC-REV-003
  Scenario: Out-of-order stale ACTIVE projection cannot overwrite a REVOKED grant
    Given tenant "tr-evpnc-emsp-01" has active hub "hubject" with valid safeguard "KVKK_STANDARD_CONTRACT"
    And tenant "tr-evpnc-emsp-01" defines purpose "ROAMING_TOKEN_SYNC" with categories "TOKEN_UID"
    And driver "drv_alpha_001" has an active grant for hub "hubject" purpose "ROAMING_TOKEN_SYNC" categories "TOKEN_UID" expiring in 3600 seconds
    When driver "drv_alpha_001" revokes the grant for hub "hubject" purpose "ROAMING_TOKEN_SYNC" with reason "USER_WITHDREW_CONSENT"
    And a stale version 1 ACTIVE projection arrives for the same grant
    Then evaluating PDP for driver "drv_alpha_001" hub "hubject" purpose "ROAMING_TOKEN_SYNC" categories "TOKEN_UID" returns "DENY" with reason "GRANT_REVOKED"

  @RC-REV-004
  Scenario: Propagation worker transitions repeated failures to FAILED_RETRYABLE then DEAD_LETTER
    Given tenant "tr-evpnc-emsp-01" has active hub "hubject" with valid safeguard "KVKK_STANDARD_CONTRACT"
    And tenant "tr-evpnc-emsp-01" defines purpose "ROAMING_TOKEN_SYNC" with categories "TOKEN_UID"
    And driver "drv_alpha_001" has an active grant for hub "hubject" purpose "ROAMING_TOKEN_SYNC" categories "TOKEN_UID" expiring in 3600 seconds
    When driver "drv_alpha_001" revokes the grant for hub "hubject" purpose "ROAMING_TOKEN_SYNC" with reason "DPO_ORDER"
    And hub "hubject" fails delivery 1 time
    Then the propagation task status is "FAILED_RETRYABLE"
    When hub "hubject" fails delivery 2 more times
    Then the propagation task status is "DEAD_LETTER"

  @RC-REV-005
  Scenario: Cached ALLOW decision is immediately evicted when revocation is ingested
    Given tenant "tr-evpnc-emsp-01" has active hub "hubject" with valid safeguard "KVKK_STANDARD_CONTRACT"
    And tenant "tr-evpnc-emsp-01" defines purpose "ROAMING_TOKEN_SYNC" with categories "TOKEN_UID"
    And driver "drv_alpha_001" has an active grant for hub "hubject" purpose "ROAMING_TOKEN_SYNC" categories "TOKEN_UID" expiring in 3600 seconds
    And tenant "tr-evpnc-emsp-01" evaluates PDP for driver "drv_alpha_001" hub "hubject" purpose "ROAMING_TOKEN_SYNC" categories "TOKEN_UID"
    When driver "drv_alpha_001" revokes the grant for hub "hubject" purpose "ROAMING_TOKEN_SYNC" with reason "USER_WITHDREW_CONSENT"
    And tenant "tr-evpnc-emsp-01" evaluates PDP for driver "drv_alpha_001" hub "hubject" purpose "ROAMING_TOKEN_SYNC" categories "TOKEN_UID"
    Then the PDP decision is "DENY" with reason "GRANT_REVOKED" and failClosed true

  @RC-NFR-002
  Scenario: Audit chain maintains SHA-256 prevHash linkage and 10-year statutory retention
    Given tenant "tr-evpnc-emsp-01" has active hub "hubject" with valid safeguard "KVKK_STANDARD_CONTRACT"
    And tenant "tr-evpnc-emsp-01" defines purpose "ROAMING_TOKEN_SYNC" with categories "TOKEN_UID"
    When driver "drv_alpha_001" creates an explicit grant for hub "hubject" purpose "ROAMING_TOKEN_SYNC" categories "TOKEN_UID" ttlSeconds 3600
    And driver "drv_alpha_001" revokes the grant for hub "hubject" purpose "ROAMING_TOKEN_SYNC" with reason "USER_WITHDREW_CONSENT"
    Then the audit chain for tenant "tr-evpnc-emsp-01" passes SHA-256 linkage verification with 10 year retention

  @RC-NFR-003
  Scenario: Kafka events carry CloudEvents headers and strictly pseudonymous identifiers
    Given tenant "tr-evpnc-emsp-01" has active hub "hubject" with valid safeguard "KVKK_STANDARD_CONTRACT"
    And tenant "tr-evpnc-emsp-01" defines purpose "ROAMING_TOKEN_SYNC" with categories "TOKEN_UID"
    When driver "drv_alpha_001" creates an explicit grant for hub "hubject" purpose "ROAMING_TOKEN_SYNC" categories "TOKEN_UID" ttlSeconds 3600
    Then all emitted Kafka events include required CloudEvents headers and zero raw PII fields
