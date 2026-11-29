Feature: Consent Catalogue, Grant Lifecycle, Receipts, and Multi-Tenant Isolation

  @RC-CAT-001
  Scenario: Tenant-scoped roaming hub catalogue rejects unknown or inactive hubs
    Given tenant "tr-evpnc-emsp-01" has active hub "hubject" in country "DE"
    And tenant "tr-evpnc-emsp-01" has inactive hub "gireve-disabled" in country "FR"
    When an evaluation or grant targets inactive hub "gireve-disabled" in tenant "tr-evpnc-emsp-01"
    Then the operation is rejected with code "HUB_INACTIVE"

  @RC-CAT-002
  Scenario: Purpose catalogue binds allowed data categories per processing purpose
    Given tenant "tr-evpnc-emsp-01" defines purpose "ROAMING_TOKEN_SYNC" with categories "TOKEN_UID,EMAID_CONTRACT_REF"
    When a grant requests unmapped category "CDR_SETTLEMENT_DATA" for purpose "ROAMING_TOKEN_SYNC"
    Then the grant request is rejected with code "CATEGORY_NOT_IN_PURPOSE"

  @RC-CAT-003
  Scenario: Versioned consent notice pins canonical SHA-256 content digest
    Given tenant "tr-evpnc-emsp-01" publishes notice "notice-v1" for purpose "ROAMING_TOKEN_SYNC" with text "KVKK Roaming Notice v1"
    When the notice digest is verified against canonical text "KVKK Roaming Notice v1"
    Then the SHA-256 notice digest verification succeeds

  @RC-GRANT-001
  Scenario: Explicit layered grant creation binds driver, hub, purpose, categories, and safeguard
    Given tenant "tr-evpnc-emsp-01" has active hub "hubject" with valid safeguard "KVKK_STANDARD_CONTRACT"
    And tenant "tr-evpnc-emsp-01" defines purpose "ROAMING_TOKEN_SYNC" with categories "TOKEN_UID,EMAID_CONTRACT_REF"
    When driver "drv_alpha_001" creates an explicit grant for hub "hubject" purpose "ROAMING_TOKEN_SYNC" categories "TOKEN_UID" ttlSeconds 3600
    Then the grant is stored with status "ACTIVE" and version 1

  @RC-GRANT-002
  Scenario: Idempotent grant creation replays original grant for identical Idempotency-Key
    Given tenant "tr-evpnc-emsp-01" has active hub "hubject" with valid safeguard "KVKK_STANDARD_CONTRACT"
    And tenant "tr-evpnc-emsp-01" defines purpose "ROAMING_TOKEN_SYNC" with categories "TOKEN_UID"
    When driver "drv_alpha_001" creates a grant with idempotency key "idem-grant-001" for hub "hubject" purpose "ROAMING_TOKEN_SYNC" categories "TOKEN_UID"
    And driver "drv_alpha_001" replays the grant request with idempotency key "idem-grant-001"
    Then both responses return the same grantId and version 1

  @RC-GRANT-003
  Scenario: Bounded grant expiry transitions grant to EXPIRED after expiresAt
    Given tenant "tr-evpnc-emsp-01" has active hub "hubject" with valid safeguard "KVKK_STANDARD_CONTRACT"
    And tenant "tr-evpnc-emsp-01" defines purpose "ROAMING_TOKEN_SYNC" with categories "TOKEN_UID"
    And driver "drv_alpha_001" has an active grant for hub "hubject" purpose "ROAMING_TOKEN_SYNC" categories "TOKEN_UID" expiring in 120 seconds
    When the conformance clock advances by 125 seconds
    Then evaluating PDP for driver "drv_alpha_001" hub "hubject" purpose "ROAMING_TOKEN_SYNC" categories "TOKEN_UID" returns "DENY" with reason "GRANT_EXPIRED"

  @RC-REC-001
  Scenario: Grant creation issues ISO/IEC TS 27560 consent receipt with verifiable ES256 JWS signature
    Given tenant "tr-evpnc-emsp-01" has active hub "hubject" with valid safeguard "KVKK_STANDARD_CONTRACT"
    And tenant "tr-evpnc-emsp-01" defines purpose "ROAMING_TOKEN_SYNC" with categories "TOKEN_UID"
    When driver "drv_alpha_001" creates an explicit grant for hub "hubject" purpose "ROAMING_TOKEN_SYNC" categories "TOKEN_UID" ttlSeconds 3600
    Then an ISO/IEC TS 27560 receipt is issued with algorithm "ES256" and valid JWS signature

  @RC-TEN-001
  Scenario: Multi-tenant isolation prevents tenant B from reading or evaluating tenant A grants
    Given tenant "tr-evpnc-emsp-01" has active hub "hubject" with valid safeguard "KVKK_STANDARD_CONTRACT"
    And tenant "tr-evpnc-emsp-01" defines purpose "ROAMING_TOKEN_SYNC" with categories "TOKEN_UID"
    And driver "drv_alpha_001" has an active grant for hub "hubject" purpose "ROAMING_TOKEN_SYNC" categories "TOKEN_UID" expiring in 3600 seconds
    When tenant "tr-evpnc-emsp-02" evaluates PDP for driver "drv_alpha_001" hub "hubject" purpose "ROAMING_TOKEN_SYNC" categories "TOKEN_UID"
    Then the PDP decision is "DENY" with reason "NO_ACTIVE_GRANT" and failClosed true

  @RC-TEN-002
  Scenario: Role-based principal scoping denies driver mutation by unauthorized role or another driver
    Given principal "drv_other_999" has role "DRIVER" in tenant "tr-evpnc-emsp-01"
    When principal "drv_other_999" attempts to revoke a grant belonging to "drv_alpha_001"
    Then the operation is rejected with code "FORBIDDEN_PRINCIPAL_SCOPE"
