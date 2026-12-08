# Read-only DB user for local runs

A team that shares one Postgres datastore usually wants developers' local runs
(`tiaCheckLocalChanges=true`, `tiaUpdateDBMapping=false`) to use a DB user that can't change the
mapping. Only the CI build that owns the mapping should write it. This chapter covers what such a
user needs, how Tia keeps a run that doesn't update the mapping inside those rights, and how a new
branch's schema gets the same access without a DBA.

### What a run that doesn't update the mapping writes

A run with `tiaUpdateDBMapping=false` (Gradle: `updateDBMapping = false`) reads the mapping to
select tests, and writes only rows that describe the run itself:

| Tables | Written for |
|---|---|
| `tia_test_run`, `tia_test_run_jvm` | the run's row and each test JVM's contribution, which a retry reads to recognise itself and the history rows are rebuilt from (see [Test-run history log](test-run-history.md)) |
| `tia_test_run_history`, `tia_test_run_history_trigger` | the run's history row and its selection detail |
| `tia_distributed_run*` (7 tables) | a distributed build's plan, group claims, selection and completion (see [Distributed test runs](distributed-test-runs.md)). The method stage and covered-method tables are written only by mapping builds, but reaping a stale run deletes from them |

Everything else is the mapping and only needs `SELECT`: `tia_core`, `tia_test_suite`,
`tia_test_suites_failed`, the `tia_source_*` tables, `tia_id_block`, and the `tia_library*` and
`tia_pending_library_*` tables.

### Tia never creates or migrates the DB on such a run

A user without DDL rights can't create the database, a branch schema or its tables, or run the
TEMPORARY column migrations, which need table ownership. So a run that doesn't update the mapping
doesn't try:

- **No database, schema or Tia tables:** the run stops with "The Tia DB doesn't exist in schema
  '...'. Run Tia with tiaUpdateDBMapping=true first (normally the CI build) to create the DB and
  build the mapping." This applies to H2 too: a run that doesn't update the mapping no longer
  creates Tia's schema or tables in a local H2 database.
- **A migration is pending** (the DB was last used by an older Tia): the run stops with an error
  naming the migration and asking for a mapping build with this Tia version to run first.
- **No `CREATE SCHEMA`:** the run checks that the branch schema exists through the JDBC metadata
  rather than issuing `CREATE SCHEMA IF NOT EXISTS`. Postgres checks the database's `CREATE`
  privilege before it checks whether the schema exists, so a restricted user would get
  `permission denied for database` even when the schema is there.

The flag that decides this is `updateDBMapping` itself (`JdbcDataStore`'s `managesSchema`, set by
`DataStoreFactory.fromConfig`). The Maven mojos pass `tiaUpdateDBMapping`. In Gradle, a test task
passes its own `updateDBMapping` and the report, select and distributed tasks pass the project's.
The forked test JVM passes the `tiaUpdateDBMapping` it was given. The CI build that updates the
mapping is therefore the one that creates each branch's schema and runs each new Tia version's
migrations first.

### No JaCoCo on such a run

A run that doesn't update the mapping collects no coverage, so it never connects to a JaCoCo agent
in TCP server mode and its tests don't need JaCoCo at all. A project can keep JaCoCo configured for
its CI mapping builds; nothing needs removing or reconfiguring for local runs:

- **Test JVM:** `TiaTestExecutionListener` (JUnit 5) and `TiaSpockRunListener` (Spock) only
  connect their `JacocoClient` and collect coverage when `updateDBMapping` is on.
- **Maven:** `AgentMojo` removes any JaCoCo `-javaagent` from the surefire `argLine` and sets
  `jacoco.skip=true`, so a later JaCoCo `prepare-agent` skips itself. The build logs "Tia is enabled
  but not updating the DB. Jacoco is not needed."
- **Gradle:** `TiaTestTaskConfigurer` only enables the test task's JaCoCo extension, in TCP server
  mode, when the task updates the mapping, and the plugin only applies the `jacoco` plugin when
  some test task does.

### A new branch's schema copies the existing schemas' grants

When a mapping build creates a branch's Tia tables on Postgres, `SchemaManager` gives the new
schema the access other roles have on the existing Tia schemas
(`SqlDialect.siblingSchemaGrantStatements`):

- It reads the catalog ACLs (`aclexplode`) of every other schema whose name starts with `tia_`,
  that the mapping build's user owns and that has a `tia_core` table, so a schema Tia didn't create
  is never copied from.
- Every privilege another role holds on one of those schemas, or on one of their tables, is granted
  on the new schema or on its table of the same name. The owner's own entries and grant options
  aren't copied.
- The grants come from all those schemas together rather than from one chosen template, so schemas
  created before the restricted user was set up don't matter: one correctly granted schema is
  enough.
- One INFO line reports how many grants were copied. If the copy fails, the mapping build logs a
  WARN saying the restricted user needs its access granted by hand on the new schema, and carries
  on.

H2 has no per-role access to copy, so nothing happens there.

A table added later by a migration isn't covered: the read access comes from the default
privileges below, but a new table the restricted user must write to needs a manual `GRANT`, once,
in one schema. The next new branch schema then copies it.

### Setting up the restricted user

Run once as the user that owns the Tia schemas (here `tia`, the CI user) or a superuser, connected
to the Tia database. `tia_se_reader` is the restricted user, and `tia_main` and `tia_future` are
the existing branch schemas (`\dn` in psql lists them; a schema suffix adds `_<suffix>`):

```sql
-- 1. Let the restricted user connect
GRANT CONNECT ON DATABASE <tia_database> TO tia_se_reader;

-- 2. Read access to every schema and table tia creates from now on
ALTER DEFAULT PRIVILEGES FOR ROLE tia GRANT USAGE ON SCHEMAS TO tia_se_reader;
ALTER DEFAULT PRIVILEGES FOR ROLE tia GRANT SELECT ON TABLES TO tia_se_reader;

-- 3. Each existing schema: read everything, write only the run, history and distributed tables
GRANT USAGE ON SCHEMA tia_main TO tia_se_reader;
GRANT SELECT ON ALL TABLES IN SCHEMA tia_main TO tia_se_reader;
GRANT INSERT, UPDATE, DELETE ON
    tia_main.tia_test_run,
    tia_main.tia_test_run_jvm,
    tia_main.tia_test_run_history,
    tia_main.tia_test_run_history_trigger,
    tia_main.tia_distributed_run,
    tia_main.tia_distributed_run_group,
    tia_main.tia_distributed_run_group_suite,
    tia_main.tia_distributed_run_selection,
    tia_main.tia_distributed_run_trigger,
    tia_main.tia_distributed_run_method_stage,
    tia_main.tia_distributed_run_covered_method
TO tia_se_reader;

-- repeat step 3 for tia_future
```

Notes:

- Step 2 only covers schemas and tables created after it. Step 3 covers the ones that already
  exist.
- The default privileges apply to objects created by the role named in `FOR ROLE`. If more than
  one user runs mapping builds, set them up for each of those users.
- Strictly, step 3 is only needed on one existing schema: the next new branch schema copies the
  write grants from it. Granting every existing schema lets developers use them straight away.
- A `GRANT` fails if one of the tables in its list is missing, which happens on a schema last used
  by a Tia version older than that table. Run a mapping build with the current version on it first.

Developers then configure the restricted user for their local runs, through any of the channels in
[Database credentials](database-credentials.md).

### What this protects against

The mapping tables are read-only for the restricted user in Postgres itself, not just by Tia's
flags. A developer who sets `tiaUpdateDBMapping=true` by mistake gets a permission error on the
first mapping write, and the stored mapping is left untouched. The restricted user also can't
create schemas or tables, drop anything, or change the database's structure.

### Verified end to end

On the `junit5-git-maven-postgres` fixture, as a real restricted role set up with the SQL above:

- A local run with an uncommitted change to a covered method selected the right suite and wrote one
  `LOCAL` history row. `tia_core` was unchanged.
- The same user with `tiaUpdateDBMapping=true` was refused with `permission denied for database`,
  and the mapping was unchanged.
- A mapping build as `tia` that created a new branch schema copied 56 grants onto it: read on every
  table, write on the run, history and distributed tables only. The restricted user's local run on
  the new schema then worked.
- A run against a schema that didn't exist stopped with the error above and created nothing.
- A distributed build as the restricted user (plan, two runners, completion) claimed, ran, sealed
  and wrote its history row, without touching the mapping.
