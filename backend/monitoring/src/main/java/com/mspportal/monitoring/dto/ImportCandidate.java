package com.mspportal.monitoring.dto;

import java.util.Map;
import java.util.UUID;

/**
 * A host of a connection as the Import Devices dialog lists it, with what importing it through that connection would do now:
 * the dialog shows the rules import applies instead of working them out itself.
 */
public record ImportCandidate(String externalId, String name, String type, Map<String, Object> rawProperties,
                              Status status, UUID siteId, String reason) {

    public enum Status {
        /** Import creates a device. */
        NEW,
        /** Already a device through this connection, in {@code siteId} (null: no site); import moves it to the chosen site. */
        IN_PORTAL,
        /** A device another connection of the tenant lost, in {@code siteId}: import moves it here, in its site; {@code reason} says from where. */
        MOVES_HERE,
        /** Another connection owns the host; import refuses it, saying {@code reason}. */
        BLOCKED
    }
}
