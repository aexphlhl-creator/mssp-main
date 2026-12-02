-- V59: Bổ sung mốc thời gian thành công riêng cho phase job sync của Commvault provider
ALTER TABLE provider_connections 
ADD COLUMN last_successful_job_sync_at TIMESTAMP WITH TIME ZONE NULL;
