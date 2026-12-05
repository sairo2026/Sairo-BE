-- Synthetic fixture for a fresh Compose PostgreSQL volume only.
CREATE ROLE boundary_migrator LOGIN NOINHERIT PASSWORD 'isolated-migrator';
CREATE ROLE sairo_member_runtime LOGIN NOINHERIT PASSWORD 'isolated-member';
CREATE ROLE sairo_operator_runtime LOGIN NOINHERIT PASSWORD 'isolated-operator';
ALTER DATABASE boundary_test OWNER TO boundary_migrator;
REVOKE CREATE, TEMP ON DATABASE boundary_test FROM PUBLIC;
CREATE EXTENSION pgcrypto;
