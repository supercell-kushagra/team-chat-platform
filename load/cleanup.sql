-- Deletes everything the load test created (see README.md): its workspaces with their channels and
-- messages, the sign-ins and the accounts. Real people's email addresses can't end in ".invalid".
BEGIN;
CREATE TEMP TABLE load_account ON COMMIT DROP AS
    SELECT id FROM app_user WHERE email LIKE 'load-%@loadtest.invalid' AND NOT is_demo;
DELETE FROM workspace WHERE name = 'Load test' AND owner_id IN (SELECT id FROM load_account);
DELETE FROM spring_session WHERE principal_name IN (SELECT id::text FROM load_account);
DELETE FROM app_user WHERE id IN (SELECT id FROM load_account);
COMMIT;
