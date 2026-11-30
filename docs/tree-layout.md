# Tree layout

An IDM-as-code tree is the driver set as files. `bin/idm import`,
`import-project`, `import-ldif`, and `import-live` write it. Git is the
history. The vault is where you deploy it.

This page is the plain-language map. The file-format contract (canonical XML,
package-stamp attributes, round-trip) is [model.md](model.md).

Names below are fictional. A real driver is whatever `driverset.xml` lists.

## Beside the tree

These live in the client directory, next to `tree/`, not inside it.

| Path | Committed? | What it is |
|---|---|---|
| `environments.properties` | No | Vault URL, bind DN, tier, driver-set DN, where the password comes from. One prefix per environment (`stg.`, `prd.`). |
| `secrets-<env>.properties` | No | Shim passwords, Remote Loader passwords, named passwords. The tool reads them at deploy and never prints them. |
| `cases/` | Yes | Simulator cases. `simulate --cases cases/` runs them. |
| `deploy-log/<env>.jsonl` | Yes | One JSON line per deploy or driver operation. The production gate reads it. |
| `deploy-snapshots/<env>/` | No | LDIF (and cache XDS) taken before a write. `vault.rollback --snapshot` restores an LDIF. Keep it out of git and out of chat. |
| `catalog/` | Yes | Package jars you fetched or built. Optional. |

A redacted environments file and secrets file are in [examples/](examples/).

## Inside `tree/`

```
tree/
  driverset.xml
  config-values.xml
  .gitattributes
  .package-baseline/
  library/
    library.xml
    <name>.policy.xml
    <name>.js
    <name>.mapping-table.xml
    <name>.gcv.xml
  libraries/                      other Libraries the drivers link from (read-only)
    Library@services/
      library.xml                 its DN, and its objects
      <name>.policy.xml
  drivers/
    AD Driver/
      driver.xml
      driver-filter.xml
      config-values.xml
      shim-config-info.xml
      engine-control-values.xml
      icon.gif
      <name>.policy.xml
      subscriber/
      publisher/
      entitlements/
      provisioning/
```

### `driverset.xml`

The driver-set manifest: the set's name and DN, and one `<driver>` per driver
pointing at `drivers/<name>`. This is the table of contents. Operations rewrite
it when you add or remove a driver. Do not edit it by hand.

### `config-values.xml` (next to `driverset.xml`)

Global configuration values for the whole driver set. A driver can override
the same name in its own `config-values.xml`. `query tree/ gcvs "<driver>"`
shows the value that wins and where it is defined.

### `drivers/<driver>/servers/<server>/`

Only on a driver set served by several servers: the never-sync settings
(`config-values.xml`, `shim-config-info.xml`, `engine-control-values.xml`)
that this server holds differently from the primary's, one directory per
server; `driver.xml` lists them under `<server dn>`, whose `shim-auth-server`
and `shim-auth-id` attributes carry those two settings when the server holds
them differently. `driverset.xml` records the set's server list. See [vault-deploy.md](vault-deploy.md), "Several
servers".

### `overrides/<env>.properties`

Values that differ per stage — one file per environment, `key = value`
lines for GCVs, shim parameters, engine control values and the driver's
connection settings (`drivers/<driver>.gcv.<name>`, `.ecv.<name>`,
`.shim-auth-server`, `.shim-auth-id`, `.trace-size-limit`,
`drivers/<driver>.shim.<name>`, `driverset.gcv.<name>`). The tree's own
files keep the base value; a deploy to that environment applies its file. See
[getting-started.md](getting-started.md) §3.1.

What else differs per environment goes in the same file
([existing-environments.md](existing-environments.md)):

- `drivers/<driver>.name = <name>`: that environment's vault calls the driver
  something else; compare, plan and deploy use that name, an import maps it
  back.
- `servers.<tree server's name> = <that environment's server's DN>`: one line
  per server of the tree, several onto one where the environment has fewer;
  `servers.<its server's name>.prefer = <tree server's name>` picks whose
  per-server settings a shared server takes. Required for every environment
  but the base: no two environments share a server.
- `drivers/<driver>.job.<job>.schedule` (empty = none), `.disabled`,
  `.trace-level`, `.trace-file`, `.trace-size-limit`, and
  `driverset.job.<job>.…`: a job's schedule, state and trace.

### `overrides/<env>.known.json`

Differences between two environments accepted as they are: each entry names
the other environment, the object's path, a fingerprint of the change, the
decision (`intended` or `later`), a note, who and when. A comparison leaves an
entry's difference out while the fingerprint matches, and shows it again once
the object changes. Written by `known.accept` / `known.forget`.

### `promotions/<source>.*`

Only in a project kept per environment, as the target of another project
([promotion.md](promotion.md)): `<source>.properties` maps the source's driver
names and servers to this tree's, `<source>.known.json` holds differences
accepted as they are, and `<source>.json` is the promotion record, which says
which side changed each object since it was last promoted. Written by
`promote.pair`, `promote.apply`, `promote.accept` and `promote.forget`; the map
is yours.

### `library/`

Policies, ECMAScript, mapping tables, and GCV objects shared by more than one
driver. `library.xml` lists them. A driver uses a library object by linking
it (`policy.link`); the link is recorded in that driver's `driver.xml`, and
the file stays in `library/`.

### `libraries/<alias>/`

A driver set can also use Libraries in other containers of the vault. Each one
gets a folder of its own under `libraries/`, beside `library/`
([library-containers.md](library-containers.md)). The folder's `library.xml`
records the Library's DN once (`dn="cn=Library,o=services"`) and lists its
objects. A link to one of them is `libraries/<alias>/<name>`, so two Libraries
can each hold an object of the same name and every link reaches the one it names.

Which containers get a folder:
- `import-project`: every Library a Designer project's driver set uses, other than
  its own `cn=Library`.
- `import-ldif` and `import-live`: a second Library inside the driver set (any
  Library but `cn=Library,<driver set>`), and any other container a driver links
  from that is no driver or channel.
- `import-live`, and every other read of a vault (Compare, Plan, deploy's own read,
  capture), since 0.79.0: the Libraries outside the driver
  set that its links name. A Library outside every driver set is read whole; from
  another driver set's Library, or any other container, only the objects the links
  name. An object a link names that the vault doesn't have, or that the account
  can't read, is a note naming its DN, and that link reads as unresolved.
- `import-ldif`, given an LDIF of more than the driver set: also every object of a
  Library outside every driver set, and the objects the driver set links from
  another driver set's Library. A Library that only a link reaches (its object
  isn't in the LDIF) gets a folder with just its DN, so the link keeps it.

The alias is the container's name. When another container in the tree has the
same name, the nearest parent names are added (`Library@services`,
`customizing@services.global`). It's a label: the DN in `library.xml` is what
counts. Two reads of a vault can name a folder differently; compare matches links
into these folders by DN. A read or import written over an existing tree
(`import-live`, a capture, `import-ldif`, `import-project`) keeps the tree's folder
name for a Library the tree already has.

These objects are read-only references:
- **Links** to them resolve, and a deploy writes their real DN into a driver's
  links.
- **Compare and deploy** leave them alone: a deploy never creates a copy under
  the driver set's own Library.
- **Edits:** an edit that would change one is refused, even with `--force`.
  Change it in Designer, or in that Library.

`validate` lists them as `library-other` information, one line per folder. A
finding in one never blocks a scoped deploy, which doesn't write them. Where
another Library holds a mapping table of the same name as the driver set's own,
checks read the driver set's own. In a simulator run, a driver that links two
objects of one name gets both: the one from another Library runs as
`<name>@<alias>`.

**Trees imported before 0.77.0** hold these objects in `library/`, each with a
`library.dn` entry, and only one object of each name. They still work as they
did. Import again (`import-ldif`, `import-project`, or **Update this branch** in
the web) to move them into `libraries/`. Expect one commit that rewrites the
links of every driver that uses them.

The DN is the one in the project or the LDIF. If the other Library sits elsewhere in
another environment's vault, a driver deployed there links to a DN that vault
doesn't have.

### `drivers/<driver>/driver.xml`

That driver's manifest: shim class, authentication server and id (not the
password), its trace size limit (`trace-size-limit`, the vault's
`DirXML-TraceSizeLimit`; absent when it inherits the driver set's), the trace level and file
it was read with (`dirxml-tracelevel` / `dirxml-tracefile` meta: a new driver starts with them), which environments get it (`environments="QA, PROD"`, absent = every
environment) and which it is planned for but not promoted to yet
(`planned="PROD"`), which config files exist, every policy and resource, the
entitlements, and the **linkage** — which object runs in which policy set, in
which order. The linkage is what Designer's policy flow shows. A driver whose channel
objects aren't called `Subscriber` and `Publisher` (the engine finds them by object
class) keeps their names in `channel.subscriber` / `channel.publisher` meta; a
deploy writes that driver's channel policies under them.
`query tree/ chain "<driver>" sub` prints the subscriber order.
`query tree/ fishbone "<driver>"` prints the same flow as the VS Code viewer.

### Channel directories

`subscriber/` is Identity Vault → application. `publisher/` is application →
Identity Vault. Policies that belong to the driver as a whole (schema map,
input and output transforms) sit next to `driver.xml`, not in those folders.

On disk the file is `<name>.policy.xml`, `<name>.js`, or
`<name>.mapping-table.xml`. Commands address the object by **artifact path**,
which is the name without the extension:

```
drivers/AD Driver/subscriber/ACME-sub-ctp-NormalizeTitle
library/lib-Shared
```

`show`, `refs`, `package.diff`, `rule.add`, and `policy.link` all use that
path. Quote it when the driver name contains spaces.

### Config files next to `driver.xml`

| File | What it is |
|---|---|
| `driver-filter.xml` | Which classes and attributes synchronize, per channel |
| `shim-config-info.xml` | Shim parameters (the driver's options page) |
| `engine-control-values.xml` | Engine control values for this driver |
| `config-values.xml` | This driver's GCVs |
| `icon.gif` (or `.png`) | The icon Designer and iManager show. Opaque bytes. A tree without one leaves the vault's icon alone |

Passwords are not in these files. They live in `secrets-<env>.properties`.

### `environments` and `planned` on other entries

The `<job>`, `<rbe-policy>` and `<template>` entries of `driverset.xml` (and a
driver's `<job>` entries) carry the same two attributes as a driver:
`environments` (absent = every environment) and `planned`. Compare and deploy
to an environment leave out what it doesn't get. `environments.set` sets them,
several objects at once.

### `jobs/`

`<name>.xml` for each `DirXML-Job` on the driver: the job's configuration document
(`<job-aggregation>`). The servers it runs on, its scopes and its trace settings are
on the manifest's `<job>` entry. The driver set's own jobs (a statistics job) are
`jobs/<name>.xml` beside `driverset.xml`, listed in it the same way. Read from the
vault, an LDIF, a Designer project (`Idm:Jobs`) and an export (`<jobs>`); not deployed
yet (docs/console-gaps.md §1, phase J2).

### `rbe-policies/`

Beside `driverset.xml`: `<name>.xml` for each role-based entitlement policy of the set's
Entitlements Service driver (`DirXML-SharedProfile` in the set's one `DirXML-SharedProfileSet`
container, `cn=Entitlement Policies` unless `driverset.xml`'s meta `rbe.container` says
otherwise). One `<rbe-policy name priority>` document holds the description, the membership
query (`<member-query>`, an LDAP URL), the identity it runs as, static and excluded members,
the entitlement refs it grants (`<entitlement-ref>`, the vault's `dn#0#<ref>…</ref>` values),
the editor's criteria and Designer's display document. Priorities must run 0, 1, 2 … Read from
the vault, an LDIF, a Designer project and an export; deployed (docs/console-gaps.md §9).

### `templates/`

Beside `driverset.xml`: `<name>.xml` for each e-mail notification template of the vault's
notification collection (`notfMergeTemplate` under `cn=Default Notification Collection,cn=Security`,
or the collection `driverset.xml`'s meta `templates.collection` names): the body document; the
subject and the package stamps are on the manifest's `<template>` entry. They are the vault's,
not the driver set's, but they travel with the tree: read live and from an LDIF, diffed and
deployed (docs/console-gaps.md §12). Most come from packages and carry their stamps.

### `entitlements/`

`<name>.xml` for each `DirXML-Entitlement` on the driver. Workflows grant
them; the Identity Applications read the definition from the vault. They
deploy with `vault.deploy` and do not restart the driver.

### `provisioning/`

Present on a User Application driver that has an `AppConfig` container.

```
provisioning/
  provisioning.xml
  forms/request/<name>.form.json
  forms/approval/<name>.form.json
  forms/template/<name>.form.json
  prds/<name>/definition.xml
  prds/<name>/request.xml
  objects/...                 roles, resources, entities, navigation, …
```

`form.list` and `prd.list` read this tree. `prd.flow` walks the workflow
inside a PRD. JSON forms are pretty-printed here so git diffs are readable;
the deployer writes the compact document the vault expects.

### `.package-baseline/`

The content of a packaged policy, form, PRD, or other object **before** the
first customization. The object in `drivers/` or `library/` is your current
copy and is marked customized. `package.diff tree/ <artifact-path>` shows the
difference. Do not delete the baseline if you want a later package upgrade to
know what you overrode.

### `.gitattributes`

Import writes this once:

```
# IDM-as-code: content is byte-exact vault data; never normalize line endings
* -text
```

Keep it. Vault content is bytes. If git converts a CRLF inside an ECMAScript
resource, `vault.diff` will report a change you did not make.

## What you edit, and what you do not

| You want to | Do this |
|---|---|
| Change a rule's XML | Edit the `.policy.xml` file, or `rule.add` / `artifact.set-content`, then `validate` |
| Add, link, rename, or reorder a policy | `policy.add`, `policy.link`, `policy.reorder`, `artifact.rename` |
| Change a GCV, the filter, the schema map, a mapping-table row | `gcv.set`, `filter.set-attr`, `schema-map.set`, `mapping-table.set-row` |
| Add a driver | `driver.add` |
| Customize a packaged object | Edit it through an operation. The tool marks it customized |
| Change which drivers exist in the set | An operation. Not a hand-edit of `driverset.xml` |
