package com.evpnc.consent.testkit;

import java.util.List;
import java.util.Set;

/**
 * Canonical registry of all 31 EV PnC Roaming Consent invariants ({@code RC-*}) verified by the testkit.
 */
public final class InvariantRegistry {

    public static final List<String> ALL_INVARIANTS = List.of(
            "RC-CAT-001",
            "RC-CAT-002",
            "RC-CAT-003",
            "RC-GRANT-001",
            "RC-GRANT-002",
            "RC-GRANT-003",
            "RC-REC-001",
            "RC-TEN-001",
            "RC-TEN-002",
            "RC-GATE-001",
            "RC-GATE-002",
            "RC-GATE-003",
            "RC-GATE-004",
            "RC-LEGAL-001",
            "RC-LEGAL-002",
            "RC-LEGAL-003",
            "RC-SFG-001",
            "RC-NFR-001",
            "RC-REV-001",
            "RC-REV-002",
            "RC-REV-003",
            "RC-REV-004",
            "RC-REV-005",
            "RC-NFR-002",
            "RC-NFR-003",
            "RC-RIGHTS-001",
            "RC-RIGHTS-002",
            "RC-RIGHTS-003",
            "RC-RIGHTS-004",
            "RC-SRC-001",
            "RC-CON-001");

    public static final Set<String> REQUIRED_SET = Set.copyOf(ALL_INVARIANTS);

    private InvariantRegistry() {
    }
}
