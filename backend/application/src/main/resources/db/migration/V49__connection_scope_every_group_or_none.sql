-- A connection's host group scope is one of three: the groups listed in scope_group_ids; every group the credential reads
-- (no group listed, all_groups); or no group at all (no group listed, not all_groups), for a connection whose groups were all
-- moved to another connection. No group listed used to mean every group: every existing connection keeps that meaning.
ALTER TABLE provider_connections ADD COLUMN all_groups BOOLEAN NOT NULL DEFAULT TRUE;
