-- Invented customers with the public password "demo-password". Only the demo profile runs this file.
-- The service itself has no right to create customers, or an account that may go below zero.
INSERT INTO customers (id, username, password_hash, is_operator)
SELECT id, username, '$2a$10$3SBTesowOGd1qD/VcSggmuiMt9kV8pPrWISn8teJiiHVWKNZkn/4e', is_operator
FROM (VALUES ('00000000-0000-4000-8000-000000000001'::uuid, 'operator', true),
             ('00000000-0000-4000-8000-000000000002'::uuid, 'siti', false),
             ('00000000-0000-4000-8000-000000000003'::uuid, 'budi', false),
             -- For the decisions that need two people.
             ('00000000-0000-4000-8000-000000000004'::uuid, 'operator2', true)) AS demo (id, username, is_operator)
ON CONFLICT DO NOTHING;

INSERT INTO accounts (id, owner_id, name, may_go_negative)
VALUES ('00000000-0000-4000-8000-0000000000a1', '00000000-0000-4000-8000-000000000001', 'Money from outside', true),
       ('00000000-0000-4000-8000-0000000000a2', '00000000-0000-4000-8000-000000000002', 'Siti''s wallet', false),
       ('00000000-0000-4000-8000-0000000000a3', '00000000-0000-4000-8000-000000000003', 'Budi''s wallet', false)
ON CONFLICT DO NOTHING;
