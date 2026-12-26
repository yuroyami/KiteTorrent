# Releasing

`v1.2.3` is a tag of one commit, and [release.yml](.github/workflows/release.yml) makes the artifacts from it. Nobody uploads from their own machine: a klib has the path of its sources in it, and that would be yours.

The artifacts are Kotlin Archives, made by [kar-publish](https://github.com/yuroyami/kar-publish). `build-plugins/kar-publish` is an unchanged copy of its tag `v0.1.0`, because the toolchain cannot load a plugin from a repository. For a newer version, replace the folder and the number in `library.module-template.yaml`.

`stage.py` signs the artifacts, publishes them into a folder and checks them there. `central.py` sends that same folder to Maven Central, with both libraries in one deployment, so that nothing is built again between the check and the upload.

## Once

1. Register the namespace `io.github.yuroyami` in the [Central Portal](https://central.sonatype.com) and make a user token there.
2. Make a key for signing, and send its public half to `keys.openpgp.org`.
3. Make an environment `maven-central` in the settings of the repository. Require a reviewer, allow only tags `v*`, and give it these secrets:

| Secret | |
|---|---|
| `SIGNING_KEY` | what `gpg --armor --export-secret-keys KEY_ID` prints |
| `SIGNING_KEY_PASSWORD` | the passphrase of the key |
| `MAVEN_CENTRAL_USERNAME`, `MAVEN_CENTRAL_PASSWORD` | the two parts of the token |

## Who

[MAINTAINERS.md](MAINTAINERS.md) says who may release, and what to do if that person is gone.

## Each time

1. See that no confirmed vulnerability is open, and that CI is green for `main`. Look at what the job `coverage` says that no test reaches, and at the last run of `long.yml`. If the tests reach more than `coverage.txt` asks for, raise it with `coverage.py --write`.
2. Set the version. The script then names each place that still says that there is no release. `api.py` has to find nothing.

    ```bash
    python3 .github/scripts/release.py --set 0.1.0
    ```

3. Try it. This publishes into a folder with your own test key, checks every file, and lets a Gradle project use it. The key comes from `KOTLIN_TOOLCHAIN_SIGNING_KEY`, `KOTLIN_TOOLCHAIN_SIGNING_KEY_ID` and `KOTLIN_TOOLCHAIN_SIGNING_KEY_PASSPHRASE`.

    ```bash
    python3 .github/scripts/stage.py /tmp/staged --consumer
    ```

4. Commit, push, and wait until CI is green for this commit.
5. Tag it.

    ```bash
    git tag -s v0.1.0 && git push origin v0.1.0
    ```

6. The workflow tests the commit again. Approve its job `upload`. It checks the tag, signs, checks the artifacts and uploads them.
7. In the portal, look at the deployment and compare it with `manifest.json` of the draft on GitHub. `evidence.tar.gz` of the draft has the results of all tests for this commit. Then publish both.
8. Begin the next version: `release.py --set 0.1.1-SNAPSHOT`, commit, push.

It fails if the tag and the version differ, if the version is a snapshot, if there is no key, or if a signature, a checksum, a license or a field of a POM is missing. Two runs from one commit and one folder give the same bytes, except for the signatures. `stage.py FOLDER --compare OTHER` shows that.

## If something goes wrong

- **Before the upload:** delete the tag, fix it on `main`, tag again.
- **After the upload, before you publish:** drop the deployment in the portal and delete the draft. Then as above.
- **Uploaded in part, or the portal refuses it:** drop it and run the job again. Nothing is public yet.
- **After you have published:** nothing can be taken back or replaced there. Fix it in a new version, and say in the changelog and in the release on GitHub what is wrong with the old one. A vulnerability gets an advisory too.
- **The key or the token leaked:** revoke the token in the portal, publish the revocation of the key, make new ones, and look for deployments that are not yours.

## A vulnerability

Fix it in the private fork of its advisory, with a test. Set the version, merge, tag as above, and publish the advisory once the artifacts can be downloaded.
