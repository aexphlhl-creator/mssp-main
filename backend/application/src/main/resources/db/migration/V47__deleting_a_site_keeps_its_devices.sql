-- Deleting a site deleted its devices, and with them their alerts and metric snapshots. A site only groups devices,
-- so its devices now stay, with no site. No IF EXISTS: a database where the constraint has another name must stop
-- here, not keep the cascade next to a new constraint.
ALTER TABLE devices
    DROP CONSTRAINT devices_site_id_fkey,
    ADD CONSTRAINT devices_site_id_fkey FOREIGN KEY (site_id) REFERENCES sites(id) ON DELETE SET NULL;
