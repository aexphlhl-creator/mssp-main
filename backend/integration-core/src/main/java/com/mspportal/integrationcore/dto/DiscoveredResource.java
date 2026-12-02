package com.mspportal.integrationcore.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class DiscoveredResource {
    private String externalId;
    private String name;
    private String type;
    private Map<String, Object> rawProperties;

    /** What the import dialogs show. The provider's own object ("source") stays on the server: import fetches it again. */
    public static final Set<String> BROWSER_PROPERTIES = Set.of("ipAddress", "status", "monitored");

    /** A copy for the browser with the summary properties only; this object's own map is left as it is. */
    public DiscoveredResource forBrowser() {
        Map<String, Object> shown = null;
        if (rawProperties != null) {
            shown = new HashMap<>(rawProperties);
            shown.keySet().retainAll(BROWSER_PROPERTIES);
        }
        return new DiscoveredResource(externalId, name, type, shown);
    }
}
