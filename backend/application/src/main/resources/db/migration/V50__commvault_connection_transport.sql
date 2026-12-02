ALTER TABLE provider_connections
    ADD COLUMN commvault_connect_ip VARCHAR(45),
    ADD COLUMN commvault_trusted_cert_pem TEXT;
