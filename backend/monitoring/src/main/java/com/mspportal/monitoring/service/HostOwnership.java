package com.mspportal.monitoring.service;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * A Zabbix host is monitored through one connection at a time. Hosts are the same when they have the same hostid on the
 * same server, and the server is recognised by its connection URL. A tenant that stops seeing the host keeps it for a week
 * against other tenants (docs/HUONG_DAN_CODEBASE.md §11, lỗi 5); within a tenant a lost host is not kept, as its data stays
 * with the same customer, and its device moves with it (M-07). Plain SQL on purpose: the check must see every tenant.
 */
@Component
public class HostOwnership {

    static final String SERVER = com.mspportal.integrationcore.entity.ProviderConnection.SERVER_SQL;

    private final JdbcTemplate jdbc;

    public HostOwnership(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * A tenant keeps a host it no longer sees for this long after it last saw it: the host may only be unreadable for a
     * while (scope or permissions changed), and another tenant taking it meanwhile would keep it for good.
     */
    public static final Duration KEPT_FOR = Duration.ofDays(7);

    /**
     * The connection that owns a host: it monitors it now ({@code lastSeen} null) or, being another tenant's, lost it less
     * than {@link #KEPT_FOR} ago. {@code connection} is its name, or its id when it has none.
     */
    public record Owner(String tenant, Instant lastSeen, String connection, boolean sameTenant) {

        /** Why the host cannot be imported through this connection; shown to MSP staff. */
        public String reason() {
            if (sameTenant) {
                return "Host is already monitored through connection '" + connection + "' of this tenant";
            }
            return lastSeen == null ? "Host is already monitored by tenant " + tenant
                    : "Host was monitored by tenant " + tenant + " until " + minute(lastSeen) + " and stays theirs until " + keptUntil();
        }

        /** Why the connection that had the host before does not take it back; shown to customers, so it names no connection. */
        public String detail() {
            if (sameTenant) {
                return "Host is monitored through another connection";
            }
            return lastSeen == null ? "Host is monitored by another tenant" : "Host is kept for another tenant until " + keptUntil();
        }

        private String keptUntil() {
            return minute(lastSeen.plus(KEPT_FOR));
        }

        private static String minute(Instant at) {
            return at.truncatedTo(ChronoUnit.MINUTES).toString();
        }
    }

    /**
     * A device of the tenant whose host another connection to the same server lost (STALE link): import moves it here
     * instead of making a second device for one machine. {@code connection} is the name of the connection that lost it,
     * or its id when it has none; {@code syncing}: a run of that connection holds its lease now.
     */
    public record LostDevice(UUID connectionId, String connection, UUID deviceId, UUID siteId, boolean syncing) {

        /** What import does with the host; shown to MSP staff. */
        public String reason() {
            return "Moves here from '" + connection + "' with its history";
        }
    }

    /**
     * Who else owns this connection's host, or null: another connection monitoring it now (device still there, mapping not
     * STALE), or another tenant's connection that lost it less than {@link #KEPT_FOR} ago. Within a tenant a lost host is
     * not kept, so a host moved to another connection is imported there at once. A STALE mapping without a time last seen
     * (older than V27) owns nothing, as before.
     */
    public Owner ownerElsewhere(UUID connectionId, String hostId) {
        return ownersElsewhere(connectionId, List.of(hostId)).get(hostId);
    }

    /** {@link #ownerElsewhere} of many hosts of the connection in one query per batch, by host id; unowned hosts are left out. */
    public Map<String, Owner> ownersElsewhere(UUID connectionId, Collection<String> hostIds) {
        Timestamp keptSince = Timestamp.from(Instant.now().minus(KEPT_FOR)); // the JVM clock, as last_synced_at is written
        Map<String, Owner> owners = new HashMap<>();
        for (List<String> batch : batches(hostIds)) {
            List<Object> args = new ArrayList<>();
            args.add(connectionId);
            args.addAll(batch);
            args.add(keptSince);
            jdbc.query("""
                    SELECT m.tenant_id, CASE WHEN m.sync_status = 'STALE' THEN m.last_synced_at END AS last_seen,
                           COALESCE(oc.display_name, CAST(oc.id AS VARCHAR)), m.tenant_id = c.tenant_id, m.external_resource_id
                    FROM provider_connections c
                    JOIN provider_connections oc ON %s = %s
                    JOIN provider_resource_mappings m ON m.provider_connection_id = oc.id
                    JOIN devices d ON d.id = m.internal_resource_id
                    WHERE c.id = ? AND m.resource_type = 'DEVICE' AND m.external_resource_id IN (%s)
                      AND m.provider_connection_id <> c.id
                      AND (m.sync_status <> 'STALE' OR (m.tenant_id <> c.tenant_id AND m.last_synced_at > ?))
                    ORDER BY last_seen NULLS FIRST
                    """.formatted(SERVER.formatted("oc.base_url"), SERVER.formatted("c.base_url"), placeholders(batch)),
                    (java.sql.ResultSet rs) -> { // rows come current owners first: a host keeps its first row
                        owners.putIfAbsent(rs.getString(5), new Owner(rs.getString(1),
                                rs.getTimestamp(2) == null ? null : rs.getTimestamp(2).toInstant(), rs.getString(3), rs.getBoolean(4)));
                    },
                    args.toArray());
        }
        return owners;
    }

    /** The device this connection's host would move here, or null: one with a device of its own here stays with that one. */
    public LostDevice lostElsewhere(UUID connectionId, String hostId) {
        return lostElsewhere(connectionId, List.of(hostId)).get(hostId);
    }

    /** {@link #lostElsewhere} of many hosts of the connection, by host id; a host lost twice gives the device that saw it last. */
    public Map<String, LostDevice> lostElsewhere(UUID connectionId, Collection<String> hostIds) {
        Map<String, LostDevice> lost = new HashMap<>();
        for (List<String> batch : batches(hostIds)) {
            List<Object> args = new ArrayList<>();
            args.add(connectionId);
            args.addAll(batch);
            jdbc.query("""
                    SELECT m.external_resource_id, oc.id, COALESCE(oc.display_name, CAST(oc.id AS VARCHAR)), d.id, d.site_id,
                           oc.sync_lease_owner IS NOT NULL AND oc.sync_lease_until > CURRENT_TIMESTAMP
                    FROM provider_connections c
                    JOIN provider_connections oc ON oc.tenant_id = c.tenant_id AND oc.id <> c.id AND %s = %s
                    JOIN provider_resource_mappings m ON m.provider_connection_id = oc.id
                    JOIN devices d ON d.id = m.internal_resource_id
                    WHERE c.id = ? AND m.resource_type = 'DEVICE' AND m.sync_status = 'STALE' AND m.external_resource_id IN (%s)
                      AND NOT EXISTS (SELECT 1 FROM provider_resource_mappings own JOIN devices od ON od.id = own.internal_resource_id
                                      WHERE own.provider_connection_id = c.id AND own.resource_type = 'DEVICE'
                                        AND own.external_resource_id = m.external_resource_id)
                    ORDER BY m.last_synced_at DESC NULLS LAST
                    """.formatted(SERVER.formatted("oc.base_url"), SERVER.formatted("c.base_url"), placeholders(batch)),
                    (java.sql.ResultSet rs) -> { // the newest row of a host comes first
                        lost.putIfAbsent(rs.getString(1), new LostDevice(rs.getObject(2, UUID.class), rs.getString(3),
                                rs.getObject(4, UUID.class), rs.getObject(5, UUID.class), rs.getBoolean(6)));
                    },
                    args.toArray());
        }
        return lost;
    }

    private static final String LINKS_OF_DEVICE = """
            provider_connection_id = ? AND (resource_type = 'DEVICE' AND internal_resource_id = ?
                OR resource_type = 'ALERT' AND internal_resource_id IN (SELECT id FROM alerts WHERE device_id = ?))""";

    /**
     * Moves the links of a lost device here, not copies them: the metric writer refuses a device linked through two
     * connections. Its own link keeps the metric cursor, so the chart goes on where it stopped; a connection only follows the
     * problems it has a link for, so without theirs it would raise them again and the old alerts would stay open for good.
     * What this connection still has of them is older and makes way. Under {@link #lockServer}, and with no run of the old
     * connection in flight: it holds the rows it loaded and would save them back.
     *
     * shortcut: a problem spanning a host of each connection has one link here, so the alert that loses it stays open until
     * closed by hand; upgrade if such problems show up split over two connections.
     */
    public void moveHere(UUID connectionId, LostDevice lost) {
        UUID from = lost.connectionId();
        UUID device = lost.deviceId();
        jdbc.update("DELETE FROM provider_resource_mappings WHERE provider_connection_id = ? AND (resource_type, external_resource_id) IN "
                + "(SELECT resource_type, external_resource_id FROM provider_resource_mappings WHERE " + LINKS_OF_DEVICE + ")",
                connectionId, from, device, device);
        jdbc.update("UPDATE provider_resource_mappings SET provider_connection_id = ? WHERE " + LINKS_OF_DEVICE, connectionId, from, device, device);
        jdbc.update("UPDATE alerts SET provider_connection_id = ? WHERE device_id = ? AND provider_connection_id = ?", connectionId, device, from);
    }

    private static final int BATCH = 1000;

    private static List<List<String>> batches(Collection<String> hostIds) {
        List<String> ids = hostIds.stream().filter(java.util.Objects::nonNull).distinct().toList(); // a host without id is nobody's
        List<List<String>> batches = new ArrayList<>();
        for (int from = 0; from < ids.size(); from += BATCH) {
            batches.add(ids.subList(from, Math.min(ids.size(), from + BATCH)));
        }
        return batches;
    }

    private static String placeholders(List<String> batch) {
        return String.join(", ", Collections.nCopies(batch.size(), "?"));
    }

    /**
     * Locks every connection to this connection's server until the transaction ends, so two imports of the same host at
     * once (by two tenants, or through two connections of one tenant) cannot both pass {@link #ownerElsewhere}.
     */
    public void lockServer(UUID connectionId) {
        jdbc.queryForList("""
                SELECT id FROM provider_connections
                WHERE %s = (SELECT %s FROM provider_connections WHERE id = ?)
                ORDER BY id FOR UPDATE""".formatted(SERVER.formatted("base_url"), SERVER.formatted("base_url")), connectionId);
    }
}
