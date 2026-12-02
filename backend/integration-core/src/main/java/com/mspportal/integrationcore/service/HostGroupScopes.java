package com.mspportal.integrationcore.service;

import com.mspportal.common.exception.ApiException;
import com.mspportal.common.tenant.TenantContext;
import com.mspportal.integrationcore.entity.ProviderConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * On one Zabbix server a host group is in the scope of one connection: two connections with a group in common both list its
 * hosts, while each host is monitored through one connection only, so the other offers hosts it can never import and the
 * devices of the two swap whenever a scope changes. A connection saved before to read every group reads the groups of the
 * others too: nothing is added next to it, and it is not moved to a server with another connection. Plain SQL on purpose:
 * the check must see every tenant.
 */
@Component
public class HostGroupScopes {

    private final JdbcTemplate jdbc;

    public HostGroupScopes(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * What the other connections to one server have, each named as "'Sync T'", or "'Load A' of tenant SYS_ADMIN" for another
     * tenant's (only MSP staff manage connections): {@code groups} the listed groups and the connection that has each,
     * {@code everyGroupBy} a connection that reads every group, {@code otherConnection} any of them (null: none).
     */
    public record ServerScopes(Map<String, String> groups, String everyGroupBy, String otherConnection) {

        /**
         * Refuses a save that adds {@code addedGroups}, or every group when {@code addsEveryGroup}. A save is checked for what
         * it adds only, so a clash saved before the check is undone one connection at a time.
         */
        // shortcut: two admins saving clashing scopes at the same moment both pass; lock the server's connections if that happens
        public void refuse(Collection<String> addedGroups, boolean addsEveryGroup) {
            if (addsEveryGroup && otherConnection != null) {
                throw ApiException.badRequest("Connection " + otherConnection + " also uses this server, and every group would "
                        + "include its hosts: choose this connection's host groups instead.");
            }
            if (!addedGroups.isEmpty() && everyGroupBy != null) {
                throw ApiException.badRequest("Connection " + everyGroupBy + " reads every group of this server: choose its host "
                        + "groups first, then this connection's.");
            }
            for (String group : addedGroups) {
                if (groups.containsKey(group)) {
                    throw ApiException.badRequest("Host group " + group + " is already in the scope of connection " + groups.get(group)
                            + " on the same server. A host is monitored through one connection only: remove the group from one of them.");
                }
            }
        }
    }

    /** The scopes of the connections to the server of {@code baseUrl} but {@code self} (null for a new connection). */
    public ServerScopes onServer(UUID self, String baseUrl) {
        Map<String, String> groups = new HashMap<>();
        String everyGroupBy = null;
        String otherConnection = null;
        if (baseUrl != null) {
            for (Map<String, Object> other : jdbc.queryForList("""
                    SELECT id, COALESCE(display_name, CAST(id AS VARCHAR)) AS name, tenant_id, scope_group_ids, all_groups
                    FROM provider_connections
                    WHERE %s = %s
                    ORDER BY created_at""".formatted(ProviderConnection.SERVER_SQL.formatted("base_url"),
                    ProviderConnection.SERVER_SQL.formatted("?")), baseUrl)) {
                if (other.get("id").toString().equals(String.valueOf(self))) {
                    continue;
                }
                String tenant = (String) other.get("tenant_id");
                String connection = "'" + other.get("name") + "'" + (tenant.equals(TenantContext.getCurrentTenant()) ? "" : " of tenant " + tenant);
                java.util.Set<String> theirs = ProviderConnection.groupsOf((String) other.get("scope_group_ids"));
                theirs.forEach(group -> groups.putIfAbsent(group, connection));
                if (theirs.isEmpty() && Boolean.TRUE.equals(other.get("all_groups")) && everyGroupBy == null) {
                    everyGroupBy = connection;
                }
                if (otherConnection == null) {
                    otherConnection = connection;
                }
            }
        }
        return new ServerScopes(groups, everyGroupBy, otherConnection);
    }
}
