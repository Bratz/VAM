-- A TestMNC treasurer for the MCP gateway's login form, so Claude can be
-- connected as MNC Holdings (TEST-MNC-001) the way database/seed/demo_treasurers.sql
-- connects the other demo corporates. Same password as those accounts
-- (documented there), hashed with pgcrypto's BCrypt. VIEW on the whole corporate.
-- Idempotent: re-running changes nothing.
CREATE EXTENSION IF NOT EXISTS pgcrypto;

INSERT INTO users (id, username, email, password_hash, display_name, status, version)
VALUES ('6a1c0e55-7e5d-4c1b-9a51-111111111111', 'testmnc.treasurer', 'treasurer@testmnc.example',
        crypt('demo-password-2026', gen_salt('bf')), 'Rania Haddad', 'ACTIVE', 0)
ON CONFLICT (username) DO NOTHING;

INSERT INTO user_account_access (id, user_id, corporate_id, access_level, version)
SELECT gen_random_uuid(), u.id, c.id, 'VIEW', 0
FROM users u JOIN corporates c ON c.corporate_id = 'TEST-MNC-001'
WHERE u.username = 'testmnc.treasurer'
  AND NOT EXISTS (SELECT 1 FROM user_account_access a WHERE a.user_id = u.id AND a.corporate_id = c.id);
