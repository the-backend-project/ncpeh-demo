-- The users and roles of the processes of ncpeh-demo in the database ncpeh, run connected to it once init-server.sql
-- has created it and the logins. Each process has a schema of its own, which its role is granted access to by the
-- migrate admin process. The contact point, the citizen portal and the application of the country of treatment stand
-- in for systems of different owners, which would have databases of their own; here they share one to keep it small.
IF DATABASE_PRINCIPAL_ID('ncpeh_api') IS NULL
    CREATE USER [ncpeh_api] FOR LOGIN [ncpeh_api]
IF DATABASE_PRINCIPAL_ID('NcpehApi') IS NULL
    CREATE ROLE [NcpehApi]
ALTER ROLE [NcpehApi] ADD MEMBER [ncpeh_api]
GO
IF DATABASE_PRINCIPAL_ID('ncpeh_portal') IS NULL
    CREATE USER [ncpeh_portal] FOR LOGIN [ncpeh_portal]
IF DATABASE_PRINCIPAL_ID('NcpehPortal') IS NULL
    CREATE ROLE [NcpehPortal]
ALTER ROLE [NcpehPortal] ADD MEMBER [ncpeh_portal]
GO
IF DATABASE_PRINCIPAL_ID('ncpeh_treatment') IS NULL
    CREATE USER [ncpeh_treatment] FOR LOGIN [ncpeh_treatment]
IF DATABASE_PRINCIPAL_ID('NcpehTreatment') IS NULL
    CREATE ROLE [NcpehTreatment]
ALTER ROLE [NcpehTreatment] ADD MEMBER [ncpeh_treatment]
GO
-- The migrate admin processes, which create the schemas and their tables, and grant the roles access to them. They own
-- what they create, which lets them grant it, and need no other rights.
IF DATABASE_PRINCIPAL_ID('ncpeh_admin') IS NULL
    CREATE USER [ncpeh_admin] FOR LOGIN [ncpeh_admin]
GRANT CREATE SCHEMA, CREATE TABLE TO [ncpeh_admin]
GO
