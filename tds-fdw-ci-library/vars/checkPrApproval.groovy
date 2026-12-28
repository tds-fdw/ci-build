// Decides whether a pull request build may run, mimicking the old ghprb setup. PR code receives the CI secrets,
// so PRs from untrusted authors only run once a trusted user comments "test this please".
// Trusted = write, maintain or admin permission on the GitHub repository (asked to the GitHub API).
//
// Runs:
//   - Builds that are not for a pull request (e.g. branches of the main repository)
//   - Builds started by a Jenkins user (requires Build permission on the job)
//   - PRs whose author is trusted, unless the title contains [skip ci]
//   - Builds triggered by a PR comment (GitHub PR Comment Build plugin) written by a trusted user
// Anything else: returns false, so the caller stops before checking out PR code or loading credentials.
// Approval is per build: new commits from an untrusted author need a new "test this please".
//
// The GitHub API is called from the controller (no node), so the credential never reaches an agent.
// Requires the HTTP Request plugin. Any API problem means "not trusted" (fails closed).
boolean call(Map cfg = [:]) {
    String repo = cfg.repo ?: error('checkPrApproval: repo (owner/name) is required')
    String credentialsId = cfg.credentialsId ?: error('checkPrApproval: credentialsId is required')

    if (!env.CHANGE_ID) {
        echo 'Not a pull request build: no approval needed'
        return true
    }

    if (!currentBuild.getBuildCauses('hudson.model.Cause$UserIdCause').isEmpty()) {
        echo 'Started by a Jenkins user: approved'
        return true
    }

    // Comment trigger. The comment regex ("test this please") is configured on the job; here we only check
    // who wrote it. Fails closed if the plugin does not report the author.
    List commentCauses = currentBuild.getBuildCauses('com.adobe.jenkins.github_pr_comment_build.GitHubPullRequestCommentCause')
    if (!commentCauses.isEmpty()) {
        String commenter = commentCauses[0].commentAuthor?.toString()?.trim()
        if (commenter && isTrusted(repo, credentialsId, commenter)) {
            echo "Triggered by a comment from trusted user '${commenter}': approved"
            return true
        }
        echo "Triggered by a comment from '${commenter ?: 'unknown user'}', who has no write access to ${repo}: ignored"
        return false
    }

    String author = env.CHANGE_AUTHOR?.trim()
    if (author && isTrusted(repo, credentialsId, author)) {
        if (env.CHANGE_TITLE ==~ /(?is).*\[skip\W+ci\].*/) {
            echo 'Pull request title contains [skip ci]: not testing automatically (comment "test this please" to force)'
            return false
        }
        echo "Pull request by trusted user '${author}': approved"
        return true
    }

    echo "Pull request by '${author}', who has no write access to ${repo}. " +
        'Not testing until someone with write access comments "test this please" on the pull request.'
    return false
}

// True if login has write, maintain or admin permission on repo
private boolean isTrusted(String repo, String credentialsId, String login) {
    // GitHub logins are alphanumeric plus '-': reject anything else before building the URL
    if (!(login ==~ /[A-Za-z0-9-]+/)) {
        echo "checkPrApproval: unexpected GitHub login '${login}': not trusted"
        return false
    }
    try {
        def response = httpRequest(
            url: "https://api.github.com/repos/${repo}/collaborators/${login}/permission",
            authentication: credentialsId,
            customHeaders: [[name: 'Accept', value: 'application/vnd.github+json']],
            validResponseCodes: '100:599',
            quiet: true
        )
        if (response.status != 200) {
            echo "checkPrApproval: GitHub API returned HTTP ${response.status} for '${login}': not trusted"
            return false
        }
        String permission = parsePermission(response.content)
        echo "checkPrApproval: '${login}' has '${permission}' permission on ${repo}"
        return permission in ['admin', 'write']
    } catch (org.jenkinsci.plugins.workflow.steps.FlowInterruptedException e) {
        throw e  // build aborted: do not swallow
    } catch (Exception e) {
        echo "checkPrApproval: could not check '${login}' on GitHub (${e.message}): not trusted"
        return false
    }
}

// "permission" is admin, write (also for maintain), read (also for triage) or none.
// @NonCPS: java.util.regex.Matcher cannot be serialized across pipeline steps
@NonCPS
private static String parsePermission(String json) {
    def match = (json =~ /"permission"\s*:\s*"([a-z]+)"/)
    return match.find() ? match.group(1) : 'none'
}
