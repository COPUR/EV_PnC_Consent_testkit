Feature: Fail-Closed Roaming Decision Gate and KVKK Cross-Border Safeguards

  @RC-GATE-001
  Scenario: Fail-closed PDP returns DENY whenever no active grant exists
    Given tenant "tr-evpnc-emsp-01" has active hub "hubject" with valid safeguard "KVKK_STANDARD_CONTRACT"
    When tenant "tr-evpnc-emsp-01" evaluates PDP for driver "drv_missing_001" hub "hubject" purpose "ROAMING_TOKEN_SYNC" categories "TOKEN_UID"
    Then the PDP decision is "DENY" with reason "NO_ACTIVE_GRANT" and failClosed true

  @RC-GATE-002
  Scenario: Valid grant and safeguard yield ALLOW with cache TTL bounded to at most 900 seconds
    Given tenant "tr-evpnc-emsp-01" has active hub "hubject" with valid safeguard "KVKK_STANDARD_CONTRACT"
    And tenant "tr-evpnc-emsp-01" defines purpose "ROAMING_TOKEN_SYNC" with categories "TOKEN_UID,EMAID_CONTRACT_REF"
    And driver "drv_alpha_001" has an active grant for hub "hubject" purpose "ROAMING_TOKEN_SYNC" categories "TOKEN_UID,EMAID_CONTRACT_REF" expiring in 7200 seconds
    When tenant "tr-evpnc-emsp-01" evaluates PDP for driver "drv_alpha_001" hub "hubject" purpose "ROAMING_TOKEN_SYNC" categories "TOKEN_UID"
    Then the PDP decision is "ALLOW" with reason "GRANT_AND_SAFEGUARD_VALID" and failClosed false
    And the decision ttlSeconds is between 1 and 900

  @RC-GATE-003
  Scenario: Requested data category outside grant subset is denied fail-closed
    Given tenant "tr-evpnc-emsp-01" has active hub "hubject" with valid safeguard "KVKK_STANDARD_CONTRACT"
    And tenant "tr-evpnc-emsp-01" defines purpose "ROAMING_TOKEN_SYNC" with categories "TOKEN_UID,EMAID_CONTRACT_REF"
    And driver "drv_alpha_001" has an active grant for hub "hubject" purpose "ROAMING_TOKEN_SYNC" categories "TOKEN_UID" expiring in 3600 seconds
    When tenant "tr-evpnc-emsp-01" evaluates PDP for driver "drv_alpha_001" hub "hubject" purpose "ROAMING_TOKEN_SYNC" categories "TOKEN_UID,EMAID_CONTRACT_REF"
    Then the PDP decision is "DENY" with reason "DATA_CATEGORY_NOT_CONSENTED" and failClosed true

  @RC-GATE-004
  Scenario: DENY decisions are never cached and recover immediately when grant becomes active
    Given tenant "tr-evpnc-emsp-01" has active hub "hubject" with valid safeguard "KVKK_STANDARD_CONTRACT"
    And tenant "tr-evpnc-emsp-01" defines purpose "ROAMING_TOKEN_SYNC" with categories "TOKEN_UID"
    When tenant "tr-evpnc-emsp-01" evaluates PDP for driver "drv_alpha_001" hub "hubject" purpose "ROAMING_TOKEN_SYNC" categories "TOKEN_UID"
    Then the PDP decision is "DENY" with reason "NO_ACTIVE_GRANT" and failClosed true
    And the decision ttlSeconds is 0
    When driver "drv_alpha_001" creates an explicit grant for hub "hubject" purpose "ROAMING_TOKEN_SYNC" categories "TOKEN_UID" ttlSeconds 3600
    And tenant "tr-evpnc-emsp-01" evaluates PDP for driver "drv_alpha_001" hub "hubject" purpose "ROAMING_TOKEN_SYNC" categories "TOKEN_UID"
    Then the PDP decision is "ALLOW" with reason "GRANT_AND_SAFEGUARD_VALID" and failClosed false

  @RC-LEGAL-001
  Scenario: KVKK Art. 9 safeguard supports standard contract and adequacy mechanisms
    Given tenant "tr-evpnc-emsp-01" registers safeguard for hub "hubject" country "DE" mechanism "KVKK_STANDARD_CONTRACT" status "ACTIVE"
    Then the registered safeguard for hub "hubject" in tenant "tr-evpnc-emsp-01" has status "ACTIVE"

  @RC-LEGAL-002
  Scenario: Suspending or revoking a safeguard blocks new transfers for that hub
    Given tenant "tr-evpnc-emsp-01" has active hub "hubject" with valid safeguard "KVKK_STANDARD_CONTRACT"
    And tenant "tr-evpnc-emsp-01" defines purpose "ROAMING_TOKEN_SYNC" with categories "TOKEN_UID"
    And driver "drv_alpha_001" has an active grant for hub "hubject" purpose "ROAMING_TOKEN_SYNC" categories "TOKEN_UID" expiring in 3600 seconds
    When the DPO updates safeguard status for hub "hubject" in tenant "tr-evpnc-emsp-01" to "SUSPENDED"
    And tenant "tr-evpnc-emsp-01" evaluates PDP for driver "drv_alpha_001" hub "hubject" purpose "ROAMING_TOKEN_SYNC" categories "TOKEN_UID"
    Then the PDP decision is "DENY" with reason "SAFEGUARD_SUSPENDED" and failClosed true

  @RC-LEGAL-003
  Scenario: Expired safeguard fails closed with SAFEGUARD_EXPIRED
    Given tenant "tr-evpnc-emsp-01" registers safeguard for hub "hubject" country "DE" mechanism "KVKK_STANDARD_CONTRACT" expiring in 60 seconds
    And tenant "tr-evpnc-emsp-01" defines purpose "ROAMING_TOKEN_SYNC" with categories "TOKEN_UID"
    And driver "drv_alpha_001" has an active grant for hub "hubject" purpose "ROAMING_TOKEN_SYNC" categories "TOKEN_UID" expiring in 3600 seconds
    When the conformance clock advances by 65 seconds
    And tenant "tr-evpnc-emsp-01" evaluates PDP for driver "drv_alpha_001" hub "hubject" purpose "ROAMING_TOKEN_SYNC" categories "TOKEN_UID"
    Then the PDP decision is "DENY" with reason "SAFEGUARD_EXPIRED" and failClosed true

  @RC-SFG-001
  Scenario: Missing KVKK cross-border safeguard forces fail-closed DENY even with active grant
    Given tenant "tr-evpnc-emsp-01" has active hub "hub-no-safeguard" in country "US"
    And tenant "tr-evpnc-emsp-01" defines purpose "ROAMING_TOKEN_SYNC" with categories "TOKEN_UID"
    And driver "drv_alpha_001" has an active grant for hub "hub-no-safeguard" purpose "ROAMING_TOKEN_SYNC" categories "TOKEN_UID" expiring in 3600 seconds
    When tenant "tr-evpnc-emsp-01" evaluates PDP for driver "drv_alpha_001" hub "hub-no-safeguard" purpose "ROAMING_TOKEN_SYNC" categories "TOKEN_UID"
    Then the PDP decision is "DENY" with reason "NO_VALID_SAFEGUARD" and failClosed true

  @RC-NFR-001
  Scenario: PDP evaluates 2,000 cached and uncached requests within p95 <= 50 ms budget
    Given tenant "tr-evpnc-emsp-01" has active hub "hubject" with valid safeguard "KVKK_STANDARD_CONTRACT"
    And tenant "tr-evpnc-emsp-01" defines purpose "ROAMING_TOKEN_SYNC" with categories "TOKEN_UID"
    And driver "drv_alpha_001" has an active grant for hub "hubject" purpose "ROAMING_TOKEN_SYNC" categories "TOKEN_UID" expiring in 3600 seconds
    When 2000 PDP evaluations run for driver "drv_alpha_001" hub "hubject" purpose "ROAMING_TOKEN_SYNC" categories "TOKEN_UID"
    Then the measured p95 latency is at most 50 ms
