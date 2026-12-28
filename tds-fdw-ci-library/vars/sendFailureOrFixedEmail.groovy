def call(Map cfg = [:]) {
    String credentialId = cfg.get('credentialsId', 'tds_fdw-build-notify-emails')
    String jobLabel = cfg.get('jobLabel', env.JOB_NAME)

    def prev = currentBuild.previousBuild
    while (prev != null && prev.result == 'NOT_BUILT') {
        prev = prev.previousBuild
    }

    String prevResult = prev?.result ?: 'SUCCESS'
    String currResult = currentBuild.currentResult ?: 'FAILURE'

    boolean isFailure = currResult in ['FAILURE', 'UNSTABLE']
    boolean isFixed = (currResult == 'SUCCESS') && (prevResult in ['FAILURE', 'UNSTABLE'])

    if (!isFailure && !isFixed) {
        return
    }

    String statusLabel = isFixed ? 'FIXED' : currResult

    withCredentials([string(credentialsId: credentialId, variable: 'NOTIFY_EMAILS')]) {
        String recipients = (NOTIFY_EMAILS ?: '').trim()
        if (!recipients) {
            echo "sendFailureOrFixedEmail: credential '${credentialId}' is empty; skipping email."
            return
        }

        emailext(
            to: recipients,
            subject: "[Jenkins ${statusLabel}] ${jobLabel} #${env.BUILD_NUMBER}",
            body: """Build ${statusLabel}: ${env.BUILD_URL}
Job: ${env.JOB_NAME}
Build #: ${env.BUILD_NUMBER}
Previous result: ${prevResult}
PG_VERS: ${params.PG_VERS ?: ''}
DISTROS: ${params.DISTROS ?: ''}
CI_BUILD_REF: ${params.CI_BUILD_REF ?: 'master'}"""
        )
    }
}
