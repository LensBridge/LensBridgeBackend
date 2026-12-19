--
-- V7: presigned uploads are tracked in the database instead of in memory.
--
--   pending_uploads  one row per object key handed out with a presigned PUT, from presign
--                    until the upload is completed, rejected or abandoned. A restart between
--                    presign and complete no longer loses the key, several instances agree on
--                    it, and the object of an upload that was never completed can be found and
--                    deleted. No foreign keys: rows live for minutes, and finished ones are
--                    purged after a week.
--
-- The SQLite twin of this file must stay at the same version -- see MigrationParityTest.

create table pending_uploads (
    id uuid not null,
    object_key varchar(255) not null,
    user_id uuid not null,
    event_id uuid not null,
    status varchar(255) not null check (status in ('ISSUED','COMPLETING','COMPLETED','REJECTED')),
    created_at timestamp(6) with time zone not null,
    expires_at timestamp(6) with time zone not null,
    claimed_at timestamp(6) with time zone,
    upload_id uuid,
    primary key (id)
);
create unique index idx_pending_uploads_object_key on pending_uploads (object_key);
create index idx_pending_uploads_status_expires on pending_uploads (status, expires_at);
