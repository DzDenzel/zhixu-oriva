-- Add ECDSA P-256 relocation keypair columns to the singleton deployment_instance row.
ALTER TABLE deployment_instance
    ADD COLUMN relocation_public_key VARCHAR(255) NULL,
    ADD COLUMN relocation_private_key VARCHAR(512) NULL;
