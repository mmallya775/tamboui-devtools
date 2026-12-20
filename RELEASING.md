# Releasing

Releases go to Maven Central through the [Central Portal](https://central.sonatype.com) under the
`io.github.mmallya775` namespace. Everything Central needs (sources and javadoc jars, GPG
signatures, the upload) lives in the `release` Maven profile, so normal builds need none of it.

## One-time setup

1. **Portal token.** On central.sonatype.com: *View Account → Generate User Token*. Put it in
   `~/.m2/settings.xml` (never in the repository):

   ```xml
   <settings>
     <servers>
       <server>
         <id>central</id>
         <username><!-- token username --></username>
         <password><!-- token password --></password>
       </server>
     </servers>
   </settings>
   ```

2. **GPG key.** Create one (`gpg --full-generate-key`) and publish the public key to a key server
   Central checks, e.g. `gpg --keyserver keys.openpgp.org --send-keys <KEY_ID>`. The build signs
   with the default key and asks `gpg-agent` for the passphrase. For non-interactive use set
   `MAVEN_GPG_PASSPHRASE` in the environment, and `-Dgpg.keyname=<KEY_ID>` to pick a key.

## Release steps

Branches: `develop` is where work happens, `main` shows the latest release, and each minor
version gets a `release/X.Y` branch that holds its releases and tags (0.1.0 was tagged on
`release/0.1`). Replace `X.Y.Z` below.

1. Start from a clean `develop` that passes `mvn install` (unit tests and the plugin's invoker
   ITs) and the terminal tests (`python3 tools/run_tty_tests.py`).
2. On `develop`, set the release version in all poms, and the examples' `tamboui-devtools.version`
   (and the version in `examples/counter-app/build.gradle.kts`):

   ```bash
   mvn versions:set -DnewVersion=X.Y.Z -DgenerateBackupPoms=false
   ```

   Update `project.build.outputTimestamp` in the parent pom to the release date (reproducible
   builds), the version numbers in `README.md` and `docs/guide.md`, and `CHANGELOG.md` (rename
   *Unreleased* to `[X.Y.Z] - date`, start a new empty *Unreleased*, fix the links at the bottom).
   Commit: `Release X.Y.Z`.
3. Create the release branch from that commit: `git switch -c release/X.Y`. Fixes needed only to
   get the release out go on this branch.
4. Dry run, with signatures: `mvn -Prelease clean verify`. Without a GPG key at hand:
   `mvn -Prelease clean verify -Dgpg.skip`.
5. Tag the commit to be published: `git tag -a vX.Y.Z -m "Release X.Y.Z"`.
6. Upload: `mvn -Prelease clean deploy`. The portal validates the bundle; it is **not** published
   yet. Check it under *Deployments* on central.sonatype.com, then press *Publish*. Publishing
   takes a few minutes; the artifacts then appear on repo.maven.apache.org (search can take
   longer).
7. Push the branch and the tag: `git push origin release/X.Y vX.Y.Z`.
8. Merge the release branch into `main` and push it, so the default branch shows the release.
9. Back on `develop`: bring over any fix made on the release branch (merge or cherry-pick), then
   bump to the next development version (`mvn versions:set -DnewVersion=X.Y+1.0-SNAPSHOT
   -DgenerateBackupPoms=false`, plus the examples) and commit (`Start X.Y+1.0 development`).

### Patch releases

Fix on `develop` first, then cherry-pick onto `release/X.Y`, set version `X.Y.Z+1` there and
follow steps 4 to 8 from that branch.

Notes:

- A `deploy` of a `-SNAPSHOT` version goes to the portal's snapshot repository, which has to be
  enabled for the namespace first. Don't run `deploy` by accident on develop.
- Published versions can't be changed or deleted. If something is wrong after publishing, release
  a new patch version.
- To check a release as a new user would, build an example against it with an empty local
  repository: `mvn -Dmaven.repo.local=/tmp/empty-m2 -Dtamboui-devtools.version=X.Y.Z compile` in
  `examples/counter-app`.
