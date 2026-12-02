-- A site code (identifier) is unique within a tenant, whatever its case; an empty code is no code. The service checks
-- first and answers 409 with the site that has it; this index stops two requests that both passed the check at once.
UPDATE sites SET identifier = NULLIF(trim(identifier), '') WHERE identifier IS DISTINCT FROM NULLIF(trim(identifier), '');
CREATE UNIQUE INDEX uq_sites_tenant_identifier ON sites (tenant_id, lower(identifier)) WHERE identifier IS NOT NULL;

-- A deleted site left its tickets pointing at nothing (no foreign key): the ticket page showed a cut id, and linking
-- a device to such a ticket was refused as "not in the ticket's site". The site's tickets now lose the site and keep
-- everything else; SiteService refuses to delete a site that still has unresolved tickets.
UPDATE tickets SET site_id = NULL WHERE site_id IS NOT NULL AND NOT EXISTS (SELECT 1 FROM sites s WHERE s.id = tickets.site_id);
ALTER TABLE tickets ADD CONSTRAINT tickets_site_id_fkey FOREIGN KEY (site_id) REFERENCES sites(id) ON DELETE SET NULL;
