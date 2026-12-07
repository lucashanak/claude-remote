package com.clauderemote.session.service.crp.install

/**
 * The rules of the crd pin a build compiles in (D7): `:shared:generateCrdRelease` (`shared/build.gradle.kts`, block
 * "crd release (B2 I)") stops the build when [pinProblem] says something.
 *
 * A build script cannot call code of the module it builds, so the generator carries the same function: the lines
 * between the two markers are byte-identical here and in the task class `GenerateCrdRelease`, and
 * `CrdPinRulesTest` checks that (and that the task throws on its answer) besides testing the rules themselves. A change
 * of the rules is made in both places at once, or that test fails.
 *
 * Version, SHA and URL rules are those of [CrdVersion] / [CrdRelease] / the installer (`CRD_VER`, `CRD_SHA`): the same
 * test checks the three agree.
 */
internal object CrdPinRules {
    // >>> crd pin rules (byte-identical in shared/build.gradle.kts and CrdPinRules.kt; CrdPinRulesTest)
    fun pinProblem(ver: String, sha: String, url: String, required: Boolean): String? {
        val given = listOf(ver, sha, url).count { it.isNotEmpty() }
        if (given == 0) return if (required) "crd pin required (-PcrdPinRequired=true) but -PcrdVer/-PcrdSha/-PcrdUrl are missing" else null
        if (given != 3) return "crd pin: give all of -PcrdVer, -PcrdSha and -PcrdUrl, or none"
        if (!Regex("(0|[1-9][0-9]{0,8})\\.(0|[1-9][0-9]{0,8})\\.(0|[1-9][0-9]{0,8})").matches(ver)) return "crd pin: crdVer '$ver' is not x.y.z"
        if (!Regex("[0-9a-f]{64}").matches(sha)) return "crd pin: crdSha is not 64 lowercase hex"
        if (!Regex("https://github\\.com/[A-Za-z0-9._-]+/[A-Za-z0-9._-]+/releases/download/[A-Za-z0-9._-]+/crd-linux-amd64").matches(url)) {
            return "crd pin: crdUrl '$url' is not a GitHub release asset crd-linux-amd64"
        }
        if (url.length > 2048) return "crd pin: crdUrl is longer than 2048 bytes"
        return null
    }
    // <<< crd pin rules
}
