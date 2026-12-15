-- Provisions the database for local runs, a database of its own for the identity provider and one for the processes of
-- ncpeh-demo, each with a schema of its own. In other environments the platform provides the database, and a process
-- only needs a login which is member of the role given to its migrate admin process.
--
-- This part runs on master, and creates the logins and the databases. init-*.sql then sets up each database,
-- connected to it, as the local server is an Azure SQL Database, where USE can't switch to another database. All can be
-- run again.
IF NOT EXISTS (SELECT 1 FROM sys.server_principals WHERE name = 'idp')
    CREATE LOGIN [idp] WITH PASSWORD = '$(IDP_PASSWORD)'
IF NOT EXISTS (SELECT 1 FROM sys.server_principals WHERE name = 'idp_admin')
    CREATE LOGIN [idp_admin] WITH PASSWORD = '$(IDP_ADMIN_PASSWORD)'
IF NOT EXISTS (SELECT 1 FROM sys.server_principals WHERE name = 'ncpeh_api')
    CREATE LOGIN [ncpeh_api] WITH PASSWORD = '$(API_PASSWORD)'
IF NOT EXISTS (SELECT 1 FROM sys.server_principals WHERE name = 'ncpeh_portal')
    CREATE LOGIN [ncpeh_portal] WITH PASSWORD = '$(PORTAL_PASSWORD)'
IF NOT EXISTS (SELECT 1 FROM sys.server_principals WHERE name = 'ncpeh_treatment')
    CREATE LOGIN [ncpeh_treatment] WITH PASSWORD = '$(TREATMENT_PASSWORD)'
IF NOT EXISTS (SELECT 1 FROM sys.server_principals WHERE name = 'ncpeh_admin')
    CREATE LOGIN [ncpeh_admin] WITH PASSWORD = '$(ADMIN_PASSWORD)'
GO
-- CREATE DATABASE must be the only statement of its batch in Azure SQL Database, which EXEC gives it
IF DB_ID('identity_provider') IS NULL
    EXEC ('CREATE DATABASE [identity_provider] COLLATE Norwegian_100_CS_AS_SC_UTF8')
GO
IF DB_ID('ncpeh') IS NULL
    EXEC ('CREATE DATABASE [ncpeh] COLLATE Norwegian_100_CS_AS_SC_UTF8')
GO
