CREATE TABLE registration_settings (
    id INTEGER PRIMARY KEY CHECK (id = 1),
    closed INTEGER NOT NULL CHECK (closed IN (0, 1)),
    admin_bootstrapped INTEGER NOT NULL DEFAULT 0 CHECK (admin_bootstrapped IN (0, 1))
) STRICT;
INSERT INTO registration_settings(id, closed) VALUES (1, 0);

CREATE TABLE maintenance_window (
    id INTEGER PRIMARY KEY CHECK (id = 1),
    revision INTEGER NOT NULL CHECK (revision >= 0),
    started_at INTEGER NOT NULL,
    deadline_at INTEGER NOT NULL,
    CHECK ((started_at = 0 AND deadline_at = 0) OR (started_at > 0 AND deadline_at > started_at))
) STRICT;
INSERT INTO maintenance_window VALUES (1, 0, 0, 0);


CREATE TABLE instance (
 id INTEGER PRIMARY KEY CHECK(id=1),
 sid BLOB NOT NULL CHECK(length(sid)=32),
 origin TEXT NOT NULL,
 root BLOB NOT NULL CHECK(length(root)=2592),
 generation INTEGER NOT NULL CHECK(generation>0)
) STRICT;

-- Irreversible, unlinked fingerprints only. Never store names, account IDs,
-- timestamps or a mapping between the identifiers of a deleted account.
CREATE TABLE retired_identifiers (
    digest BLOB PRIMARY KEY CHECK(length(digest)=48)
) STRICT, WITHOUT ROWID;

CREATE TABLE members (
 id TEXT PRIMARY KEY CHECK(length(id)=64),
 root BLOB UNIQUE NOT NULL CHECK(length(root)=2592),
 display_name TEXT NOT NULL UNIQUE,
 display_name_key TEXT NOT NULL UNIQUE CHECK(display_name_key<>''),
 profile_revision INTEGER NOT NULL DEFAULT 0 CHECK(profile_revision>=0),
 updated_at TEXT NOT NULL DEFAULT '',
 enabled INTEGER NOT NULL DEFAULT 1 CHECK(enabled IN (0,1)),
 active INTEGER NOT NULL DEFAULT 0 CHECK(active IN (0,1)),
 is_admin INTEGER NOT NULL DEFAULT 0 CHECK(is_admin IN (0,1)),
 revision INTEGER NOT NULL DEFAULT 1 CHECK(revision>0),
 login_id TEXT NOT NULL DEFAULT '',
 login_device BLOB,
 CHECK ((login_id='' AND login_device IS NULL) OR
        (login_id<>'' AND length(login_device)=32 AND login_device IS NOT NULL AND enabled AND active)),
 FOREIGN KEY(id, login_device) REFERENCES devices(member_id,id)
) STRICT;
CREATE UNIQUE INDEX one_account_per_connection ON members(login_id) WHERE login_id<>'';

CREATE TABLE devices (
 member_id TEXT NOT NULL REFERENCES members(id) ON DELETE CASCADE,
 id BLOB NOT NULL UNIQUE CHECK(length(id)=32),
 cert BLOB UNIQUE NOT NULL,
 parent BLOB,
 login_key BLOB UNIQUE NOT NULL CHECK(length(login_key)=1568),
 claim BLOB UNIQUE CHECK(length(claim)=48),
 pair_box BLOB CHECK(length(pair_box)=60),
 PRIMARY KEY(member_id,id),
 FOREIGN KEY(member_id,parent) REFERENCES devices(member_id,id)
) STRICT;
-- Prevent a revoked key from being reintroduced under another ID or role.
CREATE TABLE registered_keys (
 public_key BLOB PRIMARY KEY,
 member_id TEXT NOT NULL REFERENCES members(id) ON DELETE CASCADE
) STRICT;
CREATE TABLE requests (
 id TEXT PRIMARY KEY,
 kind TEXT NOT NULL CHECK(kind IN ('register','recover')),
 member_id TEXT NOT NULL,
 name TEXT NOT NULL,
 root BLOB NOT NULL,
 cert BLOB NOT NULL,
 state TEXT NOT NULL DEFAULT 'pending' CHECK(state IN ('pending','approved','rejected'))
) STRICT;
CREATE UNIQUE INDEX pending_certificate ON requests(cert) WHERE state='pending';

-- NULL device denotes a permanent account ban. Only owner revocations carry user signatures.
CREATE TABLE revocations (
 member_id TEXT NOT NULL REFERENCES members(id) ON DELETE CASCADE,
 device BLOB,
 revision INTEGER NOT NULL,
 statement BLOB,
 PRIMARY KEY(member_id,revision),
 FOREIGN KEY(member_id,device) REFERENCES devices(member_id,id)
) STRICT;
CREATE UNIQUE INDEX revoked_device ON revocations(device) WHERE device IS NOT NULL;
CREATE UNIQUE INDEX revoked_account ON revocations(member_id) WHERE device IS NULL;
-- A live or banned account can never have a revocation undone. The final
-- parent deletion below is the only point at which the owner no longer exists.
CREATE TRIGGER no_unrevoke BEFORE DELETE ON revocations
WHEN EXISTS (SELECT 1 FROM members WHERE id=OLD.member_id)
BEGIN
    SELECT RAISE(ABORT,'permanent revocation');
END;
CREATE TRIGGER no_rewrite BEFORE UPDATE ON revocations BEGIN SELECT RAISE(ABORT,'permanent revocation'); END;

CREATE TABLE account_sync (
 member_id TEXT PRIMARY KEY REFERENCES members(id) ON DELETE CASCADE,
 version INTEGER NOT NULL CHECK(version>0),
 sealed BLOB NOT NULL CHECK(length(sealed)>=28)
) STRICT;
CREATE TABLE member_avatars (
    member_id TEXT PRIMARY KEY NOT NULL REFERENCES members(id) ON DELETE CASCADE,
    image_data BLOB NOT NULL CHECK (length(image_data) > 0 AND length(image_data) < 5000000),
    revision TEXT NOT NULL
) STRICT;

CREATE TABLE room_settings (
    sort_order INTEGER PRIMARY KEY AUTOINCREMENT,
    room_id TEXT NOT NULL UNIQUE,
    deleted INTEGER NOT NULL DEFAULT 0 CHECK (deleted IN (0, 1)),
    display_name TEXT NOT NULL CHECK (length(display_name) BETWEEN 1 AND 80),
    description TEXT NOT NULL DEFAULT '一个房间，几个朋友，随时聊聊。' CHECK (length(description) BETWEEN 1 AND 280),
    password_salt BLOB,
    password_hash BLOB,
    password_revision INTEGER NOT NULL DEFAULT 0 CHECK (password_revision >= 0),
    CHECK (room_id <> 'friends' OR deleted = 0),
    CHECK ((password_salt IS NULL AND password_hash IS NULL) OR
        (password_salt IS NOT NULL AND password_hash IS NOT NULL AND
         length(password_salt) = 16 AND length(password_hash) = 32))
) STRICT;
INSERT INTO room_settings(room_id, display_name) VALUES ('friends', '公开大厅');

CREATE TABLE room_join_reservations (
    member_id TEXT PRIMARY KEY NOT NULL REFERENCES members(id) ON DELETE CASCADE,
    login_id TEXT NOT NULL,
    room_id TEXT NOT NULL REFERENCES room_settings(room_id),
    entry_id TEXT NOT NULL UNIQUE,
    join_sequence INTEGER NOT NULL CHECK (join_sequence > 0),
    password_revision INTEGER NOT NULL CHECK (password_revision >= 0),
    expires_at INTEGER NOT NULL
) STRICT;

CREATE TABLE room_admissions (
    member_id TEXT PRIMARY KEY NOT NULL REFERENCES members(id) ON DELETE CASCADE,
    login_id TEXT NOT NULL,
    entry_id TEXT NOT NULL UNIQUE,
    room_id TEXT NOT NULL REFERENCES room_settings(room_id),
    join_sequence INTEGER NOT NULL CHECK (join_sequence > 0),
    expires_at INTEGER NOT NULL
) STRICT;
CREATE INDEX room_admissions_room ON room_admissions(room_id, expires_at);
CREATE INDEX room_admissions_expiry ON room_admissions(expires_at);


CREATE TABLE room_media_aliases (
 entry_id TEXT PRIMARY KEY REFERENCES room_admissions(entry_id) ON DELETE CASCADE,
 alias TEXT NOT NULL UNIQUE
) STRICT;

CREATE TABLE session_cleanup (
 entry_id TEXT PRIMARY KEY,
 room_id TEXT NOT NULL,
 member_id TEXT NOT NULL,
 login_id TEXT NOT NULL,
 alias TEXT
) STRICT;
CREATE TRIGGER queue_cleanup BEFORE DELETE ON room_admissions BEGIN
 INSERT INTO session_cleanup(entry_id,room_id,member_id,login_id,alias)
 VALUES(OLD.entry_id,OLD.room_id,OLD.member_id,OLD.login_id,(SELECT alias FROM room_media_aliases WHERE entry_id=OLD.entry_id));
END;
CREATE TRIGGER clear_login_grants AFTER UPDATE OF login_id ON members
WHEN OLD.login_id <> NEW.login_id BEGIN
 DELETE FROM room_join_reservations WHERE member_id=OLD.id;
 DELETE FROM room_admissions WHERE member_id=OLD.id;
END;

CREATE TABLE room_attachments (
    id TEXT PRIMARY KEY NOT NULL CHECK (length(id) = 32),
    room_id TEXT NOT NULL REFERENCES room_settings(room_id),
    owner_identity TEXT NOT NULL,
    transfer_id TEXT NOT NULL UNIQUE CHECK(length(transfer_id)=64),
    ciphertext_size INTEGER NOT NULL CHECK (ciphertext_size BETWEEN 16 AND 104864000),
    uploaded_chunks INTEGER NOT NULL DEFAULT 0 CHECK (uploaded_chunks >= 0),
    ciphertext_sha384 TEXT NOT NULL CHECK (length(ciphertext_sha384) = 96),
    state TEXT NOT NULL DEFAULT 'reserved' CHECK (state IN ('reserved','uploading','paused','completed','delivered','cancelled','expired')),
    revision INTEGER NOT NULL DEFAULT 1 CHECK (revision > 0),
    updated_at INTEGER NOT NULL,
    completed_at INTEGER NOT NULL DEFAULT 0,
    terminal_at INTEGER NOT NULL DEFAULT 0,
    expires_at INTEGER NOT NULL
) STRICT;
CREATE INDEX room_attachments_expiry ON room_attachments(expires_at);

CREATE TABLE attachment_recipients (
    attachment_id TEXT NOT NULL REFERENCES room_attachments(id) ON DELETE CASCADE,
    identity TEXT NOT NULL,
    state TEXT NOT NULL DEFAULT 'pending' CHECK (state IN ('pending','received','skipped')),
    PRIMARY KEY (attachment_id, identity)
) STRICT;

CREATE TABLE attachment_chunks (
    attachment_id TEXT NOT NULL REFERENCES room_attachments(id) ON DELETE CASCADE,
    chunk_index INTEGER NOT NULL CHECK (chunk_index >= 0),
    sha384 TEXT NOT NULL CHECK (length(sha384) = 96),
    PRIMARY KEY (attachment_id, chunk_index)
) STRICT;

CREATE TRIGGER erase_member AFTER DELETE ON members BEGIN
    DELETE FROM requests WHERE member_id=OLD.id;
    DELETE FROM room_attachments WHERE substr(owner_identity,1,65)=OLD.id||'.';
    DELETE FROM attachment_recipients WHERE substr(identity,1,65)=OLD.id||'.';
    -- The media worker needs only the room, entry and random SFU alias.
    UPDATE session_cleanup SET member_id='',login_id='' WHERE member_id=OLD.id;
END;
