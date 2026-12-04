/*
 * Copyright IBM Corp. 2014, 2026
 * SPDX-License-Identifier: MPL-2.0
 */

// This file is maintained in the GoogleCloudPlatform/magic-modules repository and copied into the downstream provider repositories. Any changes to this file in the downstream will be overwritten.

package builds

import jetbrains.buildServer.configs.kotlin.BuildSteps
import jetbrains.buildServer.configs.kotlin.buildSteps.ScriptBuildStep

// NOTE: this file includes Extensions of the Kotlin DSL class BuildSteps
// This allows us to reuse code in the config easily, while ensuring the same build steps can be used across builds.
// See the class's documentation: https://teamcity.jetbrains.com/app/dsl-documentation/root/build-steps/index.html

fun BuildSteps.configureGoEnv() {
    step(ScriptBuildStep {
        name = "Configure Go version using .go-version file"
        scriptContent = """
            #!/bin/bash
            set -e

            GO_VERSION=$(goenv local)
            goenv install -s "${'$'}{GO_VERSION}"
            goenv rehash

            # Verify the goenv-installed Go toolchain itself (pinned via GOENV_VERSION and
            # GOTOOLCHAIN=local) because `goenv install -s` skips reinstalling whenever the
            # version's `bin/` directory exists, even after a truncated extraction:
            #   1. `go version`: `go` binary is present and runnable
            #   2. `go tool compile -V`: compiler binary under `pkg/tool` is intact
            #   3. `go tool link -V`: linker binary under `pkg/tool` is intact
            #   4. `go list -deps net/http testing unsafe`: stdlib `src/` packages are present
            #      (explicit packages are required because `go list std` exits 0 with a warning
            #      when `src/` is truncated)
            # A non-zero exit code from any of these (e.g. `package ... is not in std`) signals
            # a corrupted installation and triggers a clean reinstall.
            verify_go_install() {
                GOENV_VERSION="${'$'}{GO_VERSION}" GOTOOLCHAIN=local go version >/dev/null &&
                GOENV_VERSION="${'$'}{GO_VERSION}" GOTOOLCHAIN=local go tool compile -V >/dev/null &&
                GOENV_VERSION="${'$'}{GO_VERSION}" GOTOOLCHAIN=local go tool link -V >/dev/null &&
                GOENV_VERSION="${'$'}{GO_VERSION}" GOTOOLCHAIN=local go list -deps net/http testing unsafe >/dev/null
            }

            if ! VERIFY_OUTPUT=$(verify_go_install 2>&1); then
                echo "Detected corrupted Go ${'$'}{GO_VERSION} installation:"
                echo "${'$'}{VERIFY_OUTPUT}"
                echo "Reinstalling Go ${'$'}{GO_VERSION}..."
                goenv uninstall -f "${'$'}{GO_VERSION}"
                goenv install -f "${'$'}{GO_VERSION}"
                goenv rehash
                verify_go_install
            fi
        """.trimIndent()
        // ${'$'} is required to allow creating a script in TeamCity that contains
        // parts like ${GO_VERSION} without having Kotlin syntax issues. For more info see:
        // https://youtrack.jetbrains.com/issue/KT-2425/Provide-a-way-for-escaping-the-dollar-sign-symbol-in-multiline-strings-and-string-templates
    })
}

fun BuildSteps.setGitCommitBuildId() {
    step(ScriptBuildStep {
        name = "Set build id as shortened git commit hash"
        scriptContent = """
            #!/bin/bash
            GIT_HASH=%system.build.vcs.number%
            GIT_HASH_SHORT=${'$'}{GIT_HASH:0:7}
            echo "##teamcity[buildNumber '${'$'}{GIT_HASH_SHORT}']"
        """.trimIndent()
        // ${'$'} is required to allow creating a script in TeamCity that contains
        // parts like ${GIT_HASH_SHORT} without having Kotlin syntax issues. For more info see:
        // https://youtrack.jetbrains.com/issue/KT-2425/Provide-a-way-for-escaping-the-dollar-sign-symbol-in-multiline-strings-and-string-templates
    })
}

fun BuildSteps.tagBuildToIndicateTriggerMethod() {
    step(ScriptBuildStep {
        name = "Set build tag to indicate if build is run automatically or manually triggered"
        scriptContent = """
            #!/bin/bash
            TRIGGERED_BY_USERNAME=%teamcity.build.triggeredBy.username%

            if [[ "${'$'}TRIGGERED_BY_USERNAME" = "n/a" ]] ; then
                echo "Build was triggered as part of automated testing. We know this because the \`triggeredBy.username\` value was \`n/a\`, value: ${'$'}{TRIGGERED_BY_USERNAME}"
                TAG="cron-trigger"
                echo "##teamcity[addBuildTag '${'$'}{TAG}']"
            else
                echo "Build was triggered manually. We know this because \`triggeredBy.username\` has a non- \`n/a\` value: ${'$'}{TRIGGERED_BY_USERNAME}"
                TAG="manual-trigger"
                echo "##teamcity[addBuildTag '${'$'}{TAG}']"
            fi
        """.trimIndent()
        // ${'$'} is required to allow creating a script in TeamCity that contains
        // parts like ${GIT_HASH_SHORT} without having Kotlin syntax issues. For more info see:
        // https://youtrack.jetbrains.com/issue/KT-2425/Provide-a-way-for-escaping-the-dollar-sign-symbol-in-multiline-strings-and-string-templates
    })
}

fun BuildSteps.downloadTerraformBinary() {
    // https://releases.hashicorp.com/terraform/0.12.28/terraform_0.12.28_linux_amd64.zip
    val terraformUrl = "https://releases.hashicorp.com/terraform/%env.TERRAFORM_CORE_VERSION%/terraform_%env.TERRAFORM_CORE_VERSION%_linux_amd64.zip"
    step(ScriptBuildStep {
        name = "Download Terraform"
        scriptContent = """
        #!/bin/bash
        echo "Downloading Terraform version %env.TERRAFORM_CORE_VERSION%"
        mkdir -p tools
        wget -O tf.zip $terraformUrl
        unzip tf.zip
        mv terraform tools/
        """.trimIndent()
    })
}

// RunSweepers runs sweepers, and relies on set build configuration parameters
fun BuildSteps.runSweepers(sweeperStepName: String) {
    step(ScriptBuildStep{
        name = sweeperStepName
        scriptContent = "go test -v \"%PACKAGE_PATH%\" -run=\"%TEST_PREFIX%\" -sweep=\"%SWEEPER_REGIONS%\" -sweep-allow-failures -sweep-run=\"%SWEEP_RUN%\" -timeout 30m -json"
    })
}

// RunAcceptanceTests runs tests for a given directory, using either:
// - TeamCity's test runner - stops remaining tests after a failure
// - jen20/teamcity-go-test - allows tests to continue after a failure, and requires a test binary
fun BuildSteps.runAcceptanceTests() {
    if (UseTeamCityGoTest) {
        step(ScriptBuildStep {
            name = "Run Tests"
            scriptContent = "go test -v \"%PACKAGE_PATH%\" -timeout=\"%TIMEOUT%h\" -test.parallel=\"%PARALLELISM%\" -run=\"%TEST_PREFIX%\" -json"
        })
    } else {
        step(ScriptBuildStep {
            name = "Compile Test Binary"
            workingDir = "%PACKAGE_PATH%"
            scriptContent = """
                #!/bin/bash
                export TEST_FILE_COUNT=$(ls ./*_test.go | wc -l)
                if test ${'$'}TEST_FILE_COUNT -gt "0"; then
                    echo "Compiling test binary"
                    go test -c -o test-binary
                else
                    echo "Skipping compilation of test binary; no Go test files found"
                fi
            """.trimIndent()
        })

        step(ScriptBuildStep {
            name = "Run via jen20/teamcity-go-test"
            workingDir = "%PACKAGE_PATH%"
            scriptContent = """
                #!/bin/bash
                if ! test -f "./test-binary"; then
                  echo "Skipping test execution; file ./test-binary does not exist."
                  exit 0
                fi
                
                export TEST_COUNT=${'$'}(./test-binary -test.list="%TEST_PREFIX%" | wc -l)
                echo "Found ${'$'}{TEST_COUNT} tests that match the given test prefix %TEST_PREFIX%"
                if test ${'$'}TEST_COUNT -le "0"; then
                  echo "Skipping test execution; no tests to run"
                  exit 0
                fi
                
                echo "Starting tests"  
                ./test-binary -test.list="%TEST_PREFIX%" | teamcity-go-test -test ./test-binary -parallelism "%PARALLELISM%" -timeout "%TIMEOUT%h"
            """.trimIndent()
        })
    }
}

fun BuildSteps.saveArtifactsToGCS() {
    step(ScriptBuildStep {
        name = "Tasks after running nightly tests: push artifacts(debug logs) to GCS"
        scriptContent = """
            #!/bin/bash
            echo "Post-test step - storage artifacts(debug logs) to GCS"

            if ! compgen -G "%teamcity.build.checkoutDir%/debug*" > /dev/null; then
                echo "No debug artifacts found; skipping GCS upload"
                exit 0
            fi

            # Authenticate gcloud CLI
            echo "${'$'}{GOOGLE_CREDENTIALS_GCS}" > google-account.json
            chmod 600 google-account.json
            gcloud auth activate-service-account --key-file=google-account.json

            # Get current date for nightly tests
            CURRENT_DATE=$(date +"%%Y-%%m-%%d") 
            # "%%" is used to escape "%" see details at https://www.jetbrains.com/help/teamcity/9.0/defining-and-using-build-parameters-in-build-configuration.html#using-build-parameters-in-build-configuration-settings

            # Detect Trigger Method 
            TRIGGERED_BY_USERNAME=%teamcity.build.triggeredBy.username%
            BRANCH_NAME=%teamcity.build.branch%
            if [[ "${'$'}TRIGGERED_BY_USERNAME" = "n/a" ]] ; then
                echo "Build was triggered as part of automated testing. We know this because the \`triggeredBy.username\` value was \`n/a\`, value: ${'$'}{TRIGGERED_BY_USERNAME}"
                FOLDER="nightly/%teamcity.project.id%/${'$'}{CURRENT_DATE}"
            else
                echo "Build was triggered manually. We know this because \`triggeredBy.username\` has a non- \`n/a\` value: ${'$'}{TRIGGERED_BY_USERNAME}"
                FOLDER="manual/%teamcity.project.id%/${'$'}{BRANCH_NAME}"
            fi

            echo "Uploading artifacts to GCS folder: ${'$'}{FOLDER}"
            # Copy logs to GCS
            gsutil -m cp %teamcity.build.checkoutDir%/debug* gs://teamcity-logs/${'$'}{FOLDER}/%env.BUILD_NUMBER%/

            # Cleanup
            rm google-account.json
            gcloud auth application-default revoke
            gcloud auth revoke --all

            BUILD_NUMBER="%system.build.number%"
            echo "BUILD_NUMBER: ${'$'}{BUILD_NUMBER}"

            echo "Finished"
        """.trimIndent()
        // ${'$'} is required to allow creating a script in TeamCity that contains
        // parts like ${GIT_HASH_SHORT} without having Kotlin syntax issues. For more info see:
        // https://youtrack.jetbrains.com/issue/KT-2425/Provide-a-way-for-escaping-the-dollar-sign-symbol-in-multiline-strings-and-string-templates
    })
}

// The S3 plugin we use to upload artifacts to S3 (enabling them to be accessed via the TeamCity UI later) has a limit of
// 1000 artifacts to be uploaded at a time. To avoid a situation where no artifacts are uploaded as a result of exceeding this
// limit we archive all the debug logs if they equal or exceed 1000 for a given build.
fun BuildSteps.archiveArtifactsIfOverLimit() {
    step(ScriptBuildStep {
        name = "Tasks after running nightly tests: archive artifacts(debug logs) if there are >=1000 before S3 upload"
        scriptContent = """
            #!/bin/bash
            echo "Post-test step - archive artifacts(debug logs) if there are >=1000 before S3 upload"

            # Get number of artifacts created
            ARTIFACT_COUNT=$(ls %teamcity.build.checkoutDir%/debug* | wc -l | grep -o -E '[0-9]+')

            if test ${'$'}ARTIFACT_COUNT -lt "1000"; then
                echo "Found <1000 debug artifacts; we won't archive them before upload to S3"
                exit 0
            fi

            echo "Found >=1000 debug artifacts; archiving before upload to S3"

            # Make tarball of all debug logs
            # Name should look similar to: debug-google-d2503f7-253644-TerraformProviders_GoogleCloud_GOOGLE_NIGHTLYTESTS_GOOGLE_PACKAGE_ACCESSAPPROVAL.tar.gz
            cd %teamcity.build.checkoutDir%
            ARCHIVE_NAME=debug-%PROVIDER_NAME%-%env.BUILD_NUMBER%-%system.teamcity.buildType.id%-archive.tar.gz
            tar -cf ${'$'}ARCHIVE_NAME ./debug*

            # Fail loudly if archive not made as expected
            if [ ! -f ${'$'}ARCHIVE_NAME ]; then
                echo "Archive file ${'$'}ARCHIVE_NAME not found!"

                # Allow sanity checking
                echo "Listing contents of %teamcity.build.checkoutDir%"
                ls

                exit 1
            fi

            # Remove all debug logs. These are all .txt files due to the effects of TF_LOG_PATH_MASK.
            rm ./debug*.txt

            # Allow sanity checking
            echo "Listing files matching the artifact rule value %teamcity.build.checkoutDir%/debug*"
            ls debug*

            echo "Finished"
        """.trimIndent()
        // ${'$'} is required to allow creating a script in TeamCity that contains
        // parts like ${GIT_HASH_SHORT} without having Kotlin syntax issues. For more info see:
        // https://youtrack.jetbrains.com/issue/KT-2425/Provide-a-way-for-escaping-the-dollar-sign-symbol-in-multiline-strings-and-string-templates
    })
}

fun BuildSteps.runDiffTests() {
    if (UseTeamCityGoTest) {
        step(ScriptBuildStep {
            name = "Run Diff Tests"
            scriptContent = "go test -v \"%PACKAGE_PATH%\" -timeout=\"%TIMEOUT%h\" -test.parallel=\"%PARALLELISM%\" -run=\"%TEST_PREFIX%\" -json"
        })
    } else {
        step(ScriptBuildStep {
            name = "Compile Test Binary"
            workingDir = "%PACKAGE_PATH%"
            scriptContent = """
                #!/bin/bash
                export TEST_FILE_COUNT=$(ls ./*_test.go | wc -l)
                if test ${'$'}TEST_FILE_COUNT -gt "0"; then
                    echo "Compiling test binary"
                    go test -c -o test-binary
                else
                    echo "Skipping compilation of test binary; no Go test files found"
                fi
            """.trimIndent()
        })

        step(ScriptBuildStep {
            name = "Run via scripts/teamcitytestscripts/teamcity-diff-test"
            workingDir = "%PACKAGE_PATH%"
            scriptContent = """
                #!/bin/bash
                if ! test -f "./test-binary"; then
                    echo "Skipping test execution; file ./test-binary does not exist."
                    exit 0
                fi
                
                echo "Compiling teamcity-diff-test..."
                pushd ../../../scripts/teamcitytestscripts > /dev/null
                go build -o ../../teamcity-diff-test .
                popd > /dev/null


                export TEST_COUNT=${'$'}(./test-binary -test.list="%TEST_PREFIX%" | wc -l)
                echo "Found ${'$'}{TEST_COUNT} tests that match the given test prefix %TEST_PREFIX%"
                if test ${'$'}TEST_COUNT -le "0"; then
                    echo "Skipping test execution; no tests to run"
                    exit 0
                fi
                
                echo "Starting tests"
                ./test-binary -test.list="%TEST_PREFIX%" | ../../../teamcity-diff-test -test ./test-binary -parallelism "%PARALLELISM%" -timeout "%TIMEOUT%h"
            """.trimIndent()
        })
    }
}