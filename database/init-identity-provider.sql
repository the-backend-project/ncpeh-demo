-- The users and roles of the identity provider in the database identity_provider, run connected to it once
-- init-server.sql has created it and the logins. As in the identity provider's own compose.yaml in the backend
-- repository, without its backoffice.
IF DATABASE_PRINCIPAL_ID('idp') IS NULL
    CREATE USER [idp] FOR LOGIN [idp]
IF DATABASE_PRINCIPAL_ID('IdentityProvider') IS NULL
    CREATE ROLE [IdentityProvider]
ALTER ROLE [IdentityProvider] ADD MEMBER [idp]
GO
-- The migrate admin process, which creates the schema and its tables, and grants the role access to them. It owns what
-- it creates, which lets it grant it, and needs no other rights.
IF DATABASE_PRINCIPAL_ID('idp_admin') IS NULL
    CREATE USER [idp_admin] FOR LOGIN [idp_admin]
GRANT CREATE SCHEMA, CREATE TABLE TO [idp_admin]
GO
