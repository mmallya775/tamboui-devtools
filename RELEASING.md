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

1. Start from a clean `develop` that passes `mvn install` and the terminal tests
   (`tools/tty_smoke_test.py`, `tools/tty_state_test.py`).
2. Set the release version in all poms, and the examples' `tamboui-devtools.version` (and the
   version in `examples/counter-app/build.gradle.kts`):

   ```bash
   mvn versions:set -DnewVersion=X.Y.Z -DgenerateBackupPoms=false
   ```

   Update `project.build.outputTimestamp` in the parent pom to the release date (reproducible
   builds) and any version numbers in `README.md` and `docs/guide.md`.
3. Dry run, with signatures: `mvn -Prelease clean verify`. Without a GPG key at hand:
   `mvn -Prelease clean verify -Dgpg.skip`.
4. Commit (`Release X.Y.Z`) and tag: `git tag -a vX.Y.Z -m "Release X.Y.Z"`.
5. Upload: `mvn -Prelease clean deploy`. The portal validates the bundle; it is **not** published
   yet. Check it under *Deployments* on central.sonatype.com, then press *Publish* (or add
   `-DautoPublish=true` to publish without the check).
6. Push the commit and the tag: `git push && git push origin vX.Y.Z`.
7. Bump to the next development version (`mvn versions:set -DnewVersion=X.Y+1.0-SNAPSHOT
   -DgenerateBackupPoms=false`, plus the examples) and commit (`Start X.Y+1.0 development`).

Notes:

- A `deploy` of a `-SNAPSHOT` version goes to the portal's snapshot repository, which has to be
  enabled for the namespace first. Don't run `deploy` by accident on develop.
- Published versions can't be changed or deleted. If something is wrong after publishing, release
  a new patch version.
