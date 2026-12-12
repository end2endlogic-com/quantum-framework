# Publishing Quantum Docs to GitHub Pages (gh-pages)

This module builds the documentation with Asciidoctor and publishes the generated HTML (target/site) to the `gh-pages` branch using `maven-scm-publish-plugin` during `mvn deploy`.

If you see an error like:

```
fatal: Remote branch gh-pages not found in upstream origin
```

it means the `gh-pages` branch does not exist yet. Create it once, then future deploys will work.

## One-time initialization of gh-pages

You can initialize the `gh-pages` branch in one of two ways.

### Option A: Use the provided script

From the repository root (or from the `quantum-docs` directory), run:

```bash
cd quantum-docs
bash ./scripts/init-gh-pages.sh
```

What this does:
- Creates an orphan branch named `gh-pages` with a minimal commit (`.nojekyll` and README),
- Pushes it to `origin`,
- Returns you to your previous branch.

Prerequisites:
- You have push rights to the GitHub repository.
- Your working tree is clean (no uncommitted changes).

### Option B: Manual CLI steps

```bash
# from repo root
# ensure you have no uncommitted changes

git checkout --orphan gh-pages
# remove tracked files from working tree (they will come back when you checkout your normal branch)
_git_tracked=$(git ls-files); if [ -n "$_git_tracked" ]; then git rm -rf .; fi

touch .nojekyll
printf "# GitHub Pages Branch\n\nManaged by maven-scm-publish-plugin.\n" > README.md

git add .nojekyll README.md
git commit -m "[bootstrap] Initialize gh-pages for docs publishing"

git push -u origin gh-pages

git checkout main   # or your default branch
```

### Option C: GitHub UI

- Go to your repository on GitHub.
- Click the branch dropdown, type `gh-pages`, and choose "Create branch: gh-pages from main" (or similar).
- Then go to Settings > Pages and set:
  - Source: "Deploy from a branch"
  - Branch: `gh-pages` and folder `/` (root)

> Note: **LTS** (the **1.4.2** release) is published to **`gh-pages` root** (default site URL). **1.4.3-SNAPSHOT** preview docs go under **`gh-pages/1.4.3-SNAPSHOT/`** only. See [Publishing the docs](#publishing-the-docs) below.

## Configure GitHub Pages

After `gh-pages` exists, configure Pages:
- Repository Settings > Pages:
  - Source: Deploy from a branch
  - Branch: `gh-pages`, Folder: `/` (root)

GitHub Pages will serve your docs at:
- https://<org-or-user>.github.io/<repo>/

## Publishing the docs

Once the branch exists, build and publish from the **repository root** (or use the same `-pl` paths from `quantum-docs/` if your reactor is set up that way).

The **LTS** build replaces the **root** of `gh-pages` (what visitors see first). The **1.4** build only updates **`1.4.3-SNAPSHOT/`**; that directory is **not** removed when LTS publishes. The versioned `publish-scm` execution is **skipped by default**; activate one of the profiles below.

### Profiles

| Profile | Effect |
|--------|--------|
| `docs-ghpages-lts` (alias `docs-ghpages-1.3.x`) | Publishes the built site to **`gh-pages/` root** (default URL = LTS docs, currently 1.4.2). |
| `docs-ghpages-1.4` | Publishes the built site to **`gh-pages/1.4.3-SNAPSHOT/`** (in-progress / non-default URL). |

### Commands

Build HTML/PDF only (no push to `gh-pages`):

```bash
mvn -pl quantum-docs -DskipTests -Dgpg.skip=true package
```

Publish **LTS** docs to the **site root** — **required:** `git checkout v1.4.2` (the release tag, whose parent POM is **1.4.2**). The **“Version …”** banner comes from **`${project.version}`**; building on the `1.4.3-SNAPSHOT` branch produces **1.4.3-SNAPSHOT** in the HTML even if you use the LTS profile.

```bash
mvn -pl quantum-docs -Pdocs-ghpages-lts -DskipTests -Dgpg.skip=true deploy
```

(`-Pdocs-ghpages-1.3.x` is an older alias of `-Pdocs-ghpages-lts`.)

Publish **1.4.3-SNAPSHOT** preview docs (non-default URL: `…/1.4.3-SNAPSHOT/`):

```bash
mvn -pl quantum-docs -Pdocs-ghpages-1.4 -DskipTests -Dgpg.skip=true deploy
```

Run `deploy` on its own: `package deploy` runs packaging twice and fails in `maven-jar-plugin`. Leave out `-am`, which would also deploy `quantum-parent`.

What happens on `deploy` (with a profile):

- Asciidoctor builds HTML/PDF into `quantum-docs/target/site` during `package`.
- `maven-scm-publish-plugin` checks out `gh-pages`, copies the site to **root** (LTS) or **`1.4.3-SNAPSHOT/`** (preview), and commits/pushes.

CI: pushes to branch `1.4.3-SNAPSHOT` run `-Pdocs-ghpages-1.4` via `.github/workflows/publish-quantum-docs.yml`. That workflow sets a `github-actions[bot]` git identity before `deploy`, which the gh-pages commit requires.

More detail: [PUBLISHING.md](./PUBLISHING.md).

## Authentication

The SCM publish plugin uses Maven **`server` id `github`** in `~/.m2/settings.xml` (see `quantum-docs/pom.xml`). Alternatively, ensure Git can push to `https://github.com/...` (PAT or SSH, depending on your SCM URL).

Also ensure one of the following is set up if you do not use `settings.xml` for SCM:

- Cached HTTPS credentials (Personal Access Token) for `https://github.com/...`.
- Or an SSH remote and keys (adjust `pubScmUrl` / developer connection if you prefer SSH).

## Troubleshooting

- `fatal: Remote branch gh-pages not found in upstream origin`:
  - Run the initialization script or create the branch via UI once.
- `remote: Not Found` or authentication prompts:
  - Verify you have push permissions and that your PAT/SSH auth is configured locally.
- The plugin tries to clone a URL ending with `/quantum-docs`:
  - This repository’s `pubScmUrl` is configured to the repo root. If you see a module-suffixed URL, ensure `quantum-docs/pom.xml` sets `gh.repo.scm.url` to `${project.parent.scm.developerConnection}` (already done).
- GitHub Pages shows a 404 after deploy:
  - Check Settings > Pages is set to `gh-pages`/root and wait a few minutes for propagation.

## Keeping the docs current

`DOCS_REVIEWED` records the commit the documentation was last reviewed against. Everything merged up to that commit is reflected in the docs.

List what has merged since then:

```bash
quantum-docs/scripts/docs-pending.sh
```

Each entry shows the pull request, the modules it changed, and whether the same change also touched `quantum-docs`. Add `--files` to list the changed files. Documentation-only changes are skipped. The script reads git history only, so it needs no network access.

Work through the list, update the pages, then record the new review point in the same pull request as the doc changes:

```bash
quantum-docs/scripts/docs-pending.sh --mark
```

`--mark` records `HEAD`; pass a revision to record a different commit. Run it on the documented branch before you commit the doc changes, so the recorded commit is one that exists on that branch.
