# Publishing quantum-docs to GitHub Pages (`gh-pages`)

**LTS (1.4.2)** is published to **`gh-pages` root** — that is the default documentation URL visitors see.

**1.4.3-SNAPSHOT** (in progress) is published only under **`gh-pages/1.4.3-SNAPSHOT/`**.

`maven-scm-publish-plugin` uses **`ignorePathsToDelete`** so that when LTS is pushed to the root, the **`1.4.3-SNAPSHOT/`** directory is not removed.

## Profiles

| Profile | Purpose |
|--------|---------|
| `docs-ghpages-lts` (alias `docs-ghpages-1.3.x`) | Empty `docs.ghpages.subdir` → publish to **root**; enables `publish-scm` on `deploy`. |
| `docs-ghpages-1.4` | `docs.ghpages.subdir` = `1.4.3-SNAPSHOT` → publish preview under that folder only. |

By default, versioned `publish-scm` is **skipped** unless you activate one of these profiles.

## Version line in the HTML (“Version …” on every page)

The banner uses Asciidoctor **`revnumber`** = **`${project.version}`** in `quantum-docs/pom.xml` (Maven reactor version, not the profile name).

- For **correct LTS text** at the root URL: build on the release tag **`v1.4.2`** (POM **1.4.2**), then `-Pdocs-ghpages-lts`.
- For **correct 1.4 preview text**: build on **`1.4.3-SNAPSHOT`**, then `-Pdocs-ghpages-1.4`.

## URLs

- **LTS (default):** `https://<org>.github.io/<repo>/` (and paths under it, e.g. `user-guide/index.html`).
- **1.4 preview:** `https://<org>.github.io/<repo>/1.4.3-SNAPSHOT/…`

## Examples

Build HTML/PDF only (no deploy):

```bash
mvn -pl quantum-docs -DskipTests -Dgpg.skip=true package
```

Publish **LTS** to site root (from tag `v1.4.2`):

```bash
mvn -pl quantum-docs -Pdocs-ghpages-lts -DskipTests -Dgpg.skip=true deploy
```

Publish **1.4.3-SNAPSHOT** preview:

```bash
mvn -pl quantum-docs -Pdocs-ghpages-1.4 -DskipTests -Dgpg.skip=true deploy
```

Run `deploy` on its own: `package deploy` runs packaging twice and fails in `maven-jar-plugin`. Leave out `-am`, which would also deploy `quantum-parent` to the Maven repository; the docs module only needs its parent POM, resolved from `../pom.xml`.

Preview what a publish would change (nothing is pushed) by adding `-Dscmpublish.dryRun=true`.

SCM authentication: Maven `settings.xml`, e.g. `<server><id>github</id>…` matching `quantum-docs/pom.xml`. A git credential helper for `github.com` (for example `gh auth setup-git`) also works.

The gh-pages commit uses the git identity of the process that runs Maven. A developer machine uses its existing `user.name` and `user.email`. GitHub Actions sets `github-actions[bot]` before `mvn deploy` (see `.github/workflows/publish-quantum-docs.yml`). The runner has no identity, and `git commit` fails without one. Pushes to `1.4.3-SNAPSHOT` use `-Pdocs-ghpages-1.4`, which publishes under `gh-pages/1.4.3-SNAPSHOT/`.
