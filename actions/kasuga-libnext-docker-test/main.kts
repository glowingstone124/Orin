val github = context.github ?: orin.fail("KasugaLibNext tests require a GitHub push event.")

if (github.deleted) {
    orin.log("Skipping tests for deleted ref ${github.ref ?: "<unknown>"}.")
} else {
    val repository = github.fullName?.trim() ?: orin.fail("GitHub repository full name is missing.")
    if (repository != "glowingstone124/KasugaLibNext") {
        orin.fail("Unexpected repository for KasugaLibNext tests: $repository")
    }

    val commit = github.after?.trim() ?: orin.fail("GitHub push commit SHA is missing.")
    if (!Regex("^[0-9a-f]{40}$").matches(commit)) {
        orin.fail("GitHub push commit SHA is invalid.")
    }

    val result = orin.executeSh(
        "run-tests.sh",
        mapOf(
            "github-fullname" to repository,
            "github-after" to commit,
            "github-ref" to github.ref.orEmpty(),
        ),
    )
    result.requireSuccess()
    orin.log("KasugaLibNext Docker tests passed for $commit.")
}
