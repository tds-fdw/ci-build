import org.tdsfdw.CiSupport

def call(Map cfg = [:]) {
    // PR gate: must stay first, before any checkout of PR code or use of credentials
    // Trusted = write access to approvalRepo, checked with approvalCredentialsId (see checkPrApproval)
    if ((cfg.get('requireApproval', false) as boolean) &&
            !checkPrApproval(repo: cfg.approvalRepo, credentialsId: cfg.approvalCredentialsId)) {
        currentBuild.result = 'NOT_BUILT'
        currentBuild.description = 'Waiting for approval ("test this please")'
        return
    }

    String checkoutDir = cfg.get('checkoutInSubdir', 'tds_fdw')
    boolean useBranchSourceScm = (cfg.get('useBranchSourceScm', false) as boolean)
    // Record a Jenkins changelog for tds_fdw via GitSCM (repoRef must then be a branch name)
    boolean useGitScm = (cfg.get('useGitScm', false) as boolean)
    // '?:' rather than cfg.get(key, default): callers pass params.X, which is null/empty on a job's first run
    String repoUrl = cfg.repoUrl?.toString()?.trim() ?: 'https://github.com/tds-fdw/tds_fdw.git'
    String repoRef = cfg.repoRef?.toString()?.trim() ?: 'master'
    String defaultCiBuildRepoUrl = cfg.ciBuildRepoUrl?.toString()?.trim() ?: 'https://github.com/tds-fdw/ci-build.git'
    String defaultCiBuildRef = cfg.ciBuildRef?.toString()?.trim() ?: 'master'
    int timeoutMinutes = (cfg.timeoutMinutes ?: 60) as int
    String notifyPolicy = cfg.get('notifyPolicy', 'NONE')
    String notifyCredentialsId = cfg.get('notifyCredentialsId', 'tds_fdw-build-notify-emails')

    String ciBuildRepoUrl = (params?.CI_BUILD_REPO_URL)?.trim() ?: defaultCiBuildRepoUrl
    String ciBuildRef = (params?.CI_BUILD_REF)?.trim() ?: defaultCiBuildRef

    // Supported matrix, from postgresql.properties shipped with this library (same ci-build ref it was loaded from)
    Map props = CiSupport.parsePropertiesText(libraryResource('postgresql.properties'))
    List<String> pgVers = CiSupport.splitList(props.get('SUPPORTEDPGVERS', ''))
    List<String> distros = CiSupport.splitList(props.get('SUPPORTEDDISTROS', ''))
    Set<String> ignoredCombos = CiSupport.splitList(props.get('IGNOREDCOMBINATIONS', '')) as Set

    // The matrix parameters only apply to builds started by a user. Timer (daily) and SCM/PR-triggered builds
    // always use the file: their parameter values are just the defaults saved by the previous build, which would
    // be stale right after postgresql.properties changes.
    boolean startedByUser = !currentBuild.getBuildCauses('hudson.model.Cause$UserIdCause').isEmpty()
    if (startedByUser) {
        // null means the parameter is not defined (yet): keep the file values.
        // Empty means every checkbox was unticked: an error for PG_VERS/DISTROS, "skip nothing" for IGNOREDCOMBINATIONS
        if (params?.PG_VERS != null) {
            pgVers = CiSupport.splitList(params.PG_VERS)
            if (!pgVers) {
                error "No PostgreSQL version ticked in PG_VERS"
            }
        }
        if (params?.DISTROS != null) {
            distros = CiSupport.splitList(params.DISTROS)
            if (!distros) {
                error "No distro ticked in DISTROS"
            }
        }
        if (params?.IGNOREDCOMBINATIONS != null) {
            ignoredCombos = CiSupport.splitList(params.IGNOREDCOMBINATIONS) as Set
        }
        echo "Started by a user: using PG_VERS/DISTROS/IGNOREDCOMBINATIONS from the build parameters"
    } else {
        echo "Not started by a user: using PG_VERS/DISTROS/IGNOREDCOMBINATIONS from postgresql.properties"
    }
    echo "Matrix: distros=${distros}, PostgreSQL=${pgVers}, ignored=${ignoredCombos}"
    if (!pgVers || !distros) {
        error "Both PG_VERS and DISTROS must be non-empty (check postgresql.properties at ci-build ${ciBuildRef})."
    }
    // Values end up in container/image names: reject anything unexpected (e.g. crafted via the API)
    List<String> badValues = pgVers.findAll { !(it ==~ /[0-9]+/) } + distros.findAll { !(it ==~ /[a-z0-9.]+/) }
    if (badValues) {
        error "Invalid PG_VERS/DISTROS values: ${badValues}"
    }

    boolean debugging = (params?.DEBUGGING != null) ? (params.DEBUGGING as boolean) : false
    boolean destroyContainers = (params?.DESTROY_CONTAINERS != null) ? (params.DESTROY_CONTAINERS as boolean) : true

    Map branches = [:]

    // Preparation, done once before the matrix: pin tds_fdw and ci-build to commit SHAs, so every combination
    // tests exactly the same code even if something is pushed while the build runs
    // (with branch source SCM, Jenkins already pins tds_fdw)
    String pinnedRepoRef = null
    String pinnedCiBuildRef = null
    node('x86_64-v1') {
        pinnedCiBuildRef = resolveRef(ciBuildRepoUrl, ciBuildRef)
        echo "ci-build: ${ciBuildRepoUrl} at ${ciBuildRef} pinned to ${pinnedCiBuildRef}"

        if (!useBranchSourceScm) {
            String ref = repoRef
            if (useGitScm) {
                // Single GitSCM checkout, only to record the Jenkins changelog. Kept in its own directory, never
                // touched by the matrix branches, as a full clone (the changelog needs history)
                Map scmVars = checkout(
                    changelog: true,
                    poll: false,
                    scm: [
                        $class: 'GitSCM',
                        branches: [[name: "refs/heads/${ref}"]],
                        extensions: [[$class: 'RelativeTargetDirectory', relativeTargetDir: "${checkoutDir}-changelog"]],
                        userRemoteConfigs: [[url: repoUrl]]
                    ]
                )
                pinnedRepoRef = scmVars.GIT_COMMIT
            } else {
                pinnedRepoRef = resolveRef(repoUrl, ref)
            }
            echo "tds_fdw: ${repoUrl} at ${ref} pinned to ${pinnedRepoRef}"
        }
    }

    distros.each { String distro ->
        String agentLabel = CiSupport.agentLabelForDistro(distro)

        pgVers.each { String pgVer ->
            String comboKey = "${distro}:${pgVer}"
            String branchName = "distro=${distro}, pg=${pgVer} (${agentLabel})"

            branches[branchName] = {
                node(agentLabel) {
                    timestamps {
                        ansiColor('xterm') {
                            if (ignoredCombos.contains(comboKey)) {
                                echo "${distro} with PostgreSQL ${pgVer} is in IGNOREDCOMBINATIONS; skipping."
                                return
                            }

                            String jobSlug = env.JOB_NAME.tokenize('/').first().replaceAll('_', '')
                            String containerName = "${jobSlug}-${env.BUILD_NUMBER}-${distro}-postgresql${pgVer}"
                            String imageName = "docker.io/tdsfdw/${distro}-postgresql:${pgVer}"

                            try {
                                // Per combination, so time spent waiting for a free agent does not count.
                                // Outside the finally below, so the container is still removed on timeout.
                                timeout(time: timeoutMinutes, unit: 'MINUTES') {
                                    stage("Checkout (${distro} / PG ${pgVer})") {
                                        if (useBranchSourceScm) {
                                            dir(checkoutDir) {
                                                checkout scm
                                            }
                                        } else {
                                            // Commit SHA pinned during preparation
                                            cloneRepo(repoUrl, pinnedRepoRef, checkoutDir)
                                        }

                                        cloneRepo(ciBuildRepoUrl, pinnedCiBuildRef, 'ci-build')
                                    }

                                    // Parameters are undefined only on a job's first run: then use the file's defaults
                                    String pgMinMessages = (params?.POSTGRES_MIN_MESSAGES)?.trim() ?:
                                        props.get('POSTGRES_MIN_MESSAGES_DEFAULT', 'NOTICE')
                                    String msgHandler = (params?.TDS_FDW_MSG_HANDLER)?.trim() ?:
                                        props.get('TDS_FDW_MSG_HANDLER_DEFAULT', 'notice')

                                    stage("Test (${distro} / PG ${pgVer})") {
                                        withCredentials([
                                            usernamePassword(credentialsId: 'TDS_FDW_MSSQL', usernameVariable: 'MSSQLUSER', passwordVariable: 'MSSQLPASS'),
                                            usernamePassword(credentialsId: 'TDS_FDW_POSTGRESQL', usernameVariable: 'POSTGRESUSER', passwordVariable: 'POSTGRESPASS')
                                        ]) {
                                            withEnv([
                                                "DISTRO=${distro}",
                                                "PG_VER=${pgVer}",
                                                "CONTAINER_NAME=${containerName}",
                                                "IMAGE_NAME=${imageName}",
                                                "CHECKOUT_DIR=${checkoutDir}",
                                                "DEBUGGING=${debugging}",
                                                "POSTGRES_MIN_MESSAGES=${pgMinMessages}",
                                                "TDS_FDW_MSG_HANDLER=${msgHandler}"
                                            ]) {
                                                sh '''#!/bin/bash -e
                                                CONTAINER_TOOL="/usr/bin/podman"
                                                POSTGRESDB='tds_fdw'
                                                MSSQLHOST='mgaf1hvpnc.database.windows.net'
                                                MSSQLPORT='1433'
                                                MSSQLDB='tds_fdw_jenkins'
                                                CONTAINER_WORKSPACE="/tmp/workspace"
                                                EXTRA_FLAGS="--userns=keep-id --security-opt label=disable"
                                                TDS_DIR="${CONTAINER_WORKSPACE}/${CHECKOUT_DIR}/"

                                                DEBUG_FLAG=""
                                                if [ "${DEBUGGING}" == "true" ]; then
                                                  DEBUG_FLAG="--unattended_debugging"
                                                fi

                                                echo "IMAGE: ${IMAGE_NAME}"
                                                echo "CONTAINER NAME: ${CONTAINER_NAME}"

                                                echo "Starting container..."
                                                ${CONTAINER_TOOL} pull "${IMAGE_NAME}"
                                                ${CONTAINER_TOOL} run -d --volume="${WORKSPACE}:${CONTAINER_WORKSPACE}:rw" ${EXTRA_FLAGS} --name "${CONTAINER_NAME}" "${IMAGE_NAME}"
                                                echo "Container started..."

                                                echo "Running CI..."
                                                ${CONTAINER_TOOL} exec "${CONTAINER_NAME}" /tmp/workspace/ci-build/ci --action get_info --pgver="${PG_VER}" --distro "${DISTRO}"
                                                ${CONTAINER_TOOL} exec "${CONTAINER_NAME}" /tmp/workspace/ci-build/ci --action mod_build --pgver="${PG_VER}" --distro "${DISTRO}" --tdsdir="${TDS_DIR}"
                                                ${CONTAINER_TOOL} exec "${CONTAINER_NAME}" /tmp/workspace/ci-build/ci --action mod_install --pgver="${PG_VER}" --distro "${DISTRO}" --tdsdir="${TDS_DIR}"
                                                ${CONTAINER_TOOL} exec "${CONTAINER_NAME}" /tmp/workspace/ci-build/ci --action pg_start --pgver="${PG_VER}" --distro "${DISTRO}"
                                                ${CONTAINER_TOOL} exec "${CONTAINER_NAME}" /tmp/workspace/ci-build/ci --action pg_confdb --pgver="${PG_VER}" --distro "${DISTRO}" --postgresuser="${POSTGRESUSER}" --postgrespass="${POSTGRESPASS}" --postgresdb="${POSTGRESDB}"
                                                ${CONTAINER_TOOL} exec "${CONTAINER_NAME}" /tmp/workspace/ci-build/ci --action mssql_test --pgver="${PG_VER}" --distro "${DISTRO}" --tdsdir="${TDS_DIR}" --mssqluser="${MSSQLUSER}" --mssqlpass="${MSSQLPASS}" --mssqldb="${MSSQLDB}" --mssqlhost="${MSSQLHOST}" --mssqlport="${MSSQLPORT}"
                                                ${CONTAINER_TOOL} exec "${CONTAINER_NAME}" /tmp/workspace/ci-build/ci --action pg_test --pgver="${PG_VER}" --distro "${DISTRO}" --tdsdir="${TDS_DIR}" --postgresuser="${POSTGRESUSER}" --postgrespass="${POSTGRESPASS}" --postgresdb="${POSTGRESDB}" --mssqluser="${MSSQLUSER}" --mssqlpass="${MSSQLPASS}" --mssqldb="${MSSQLDB}" --mssqlhost="${MSSQLHOST}" --mssqlport="${MSSQLPORT}" --tds_fdw_msg_handler="${TDS_FDW_MSG_HANDLER}" --postgres_min_messages="${POSTGRES_MIN_MESSAGES}" ${DEBUG_FLAG}
                                                '''
                                            }
                                        }
                                    }
                                }
                            } finally {
                                if (destroyContainers) {
                                    // Name passed via environment, never interpolated into the shell script
                                    withEnv(["CONTAINER_NAME=${containerName}"]) {
                                        sh '''#!/bin/bash -e
                                        /usr/bin/podman rm -f "${CONTAINER_NAME}" || true
                                        '''
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    try {
        parallel branches
    } finally {
        if (notifyPolicy == 'FAILURE_AND_FIXED') {
            sendFailureOrFixedEmail(credentialsId: notifyCredentialsId)
        }
    }
}

// Resolve ref (branch, tag or commit SHA) on repoUrl to a commit SHA.
// Branches win over tags (as with git clone --branch); a full 40-char SHA is returned as is; anything else fails.
private String resolveRef(String repoUrl, String ref) {
    if (!repoUrl?.trim() || !ref?.trim()) {
        error "resolveRef: empty repository URL ('${repoUrl}') or ref ('${ref}')"
    }
    withEnv(["RESOLVE_URL=${repoUrl}", "RESOLVE_REF=${ref}"]) {
        return sh(returnStdout: true, script: '''#!/bin/bash -e
        REFS="$(git ls-remote "${RESOLVE_URL}" "refs/heads/${RESOLVE_REF}" "refs/tags/${RESOLVE_REF}" "refs/tags/${RESOLVE_REF}^{}")"
        # Peeled tag (^{}) first so annotated tags give the commit, not the tag object
        for NAME in "refs/heads/${RESOLVE_REF}" "refs/tags/${RESOLVE_REF}^{}" "refs/tags/${RESOLVE_REF}"; do
          SHA="$(echo "${REFS}" | awk -v n="${NAME}" '$2 == n {print $1}')"
          if [ -n "${SHA}" ]; then
            echo "${SHA}"
            exit 0
          fi
        done
        if [[ "${RESOLVE_REF}" =~ ^[0-9a-f]{40}$ ]]; then
          echo "${RESOLVE_REF}"
          exit 0
        fi
        echo "ERROR: '${RESOLVE_REF}' is not a branch or tag of ${RESOLVE_URL}, nor a full 40-character commit SHA" >&2
        exit 1
        ''').trim()
    }
}

// Shallow-clone repoUrl at ref (branch, tag or commit SHA) into targetDir, replacing any previous content.
// Values are passed via environment so they are never interpolated into the shell script.
private void cloneRepo(String repoUrl, String ref, String targetDir) {
    if (!repoUrl?.trim() || !ref?.trim() || !targetDir?.trim()) {
        error "cloneRepo: empty repository URL ('${repoUrl}'), ref ('${ref}') or target directory ('${targetDir}')"
    }
    withEnv(["CLONE_URL=${repoUrl}", "CLONE_REF=${ref}", "CLONE_DIR=${targetDir}"]) {
        sh '''#!/bin/bash -e
        rm -rf "${CLONE_DIR}"
        # Fast path: branches and tags (skipped for full commit SHAs, which git clone --branch never accepts)
        if [[ "${CLONE_REF}" =~ ^[0-9a-f]{40}$ ]] || ! git clone -q --branch "${CLONE_REF}" --depth 1 "${CLONE_URL}" "${CLONE_DIR}" 2>/dev/null; then
          # Fallback: commit SHAs (or any ref the server allows fetching directly)
          rm -rf "${CLONE_DIR}"
          git init -q "${CLONE_DIR}"
          git -C "${CLONE_DIR}" remote add origin "${CLONE_URL}"
          git -C "${CLONE_DIR}" fetch -q --depth 1 origin "${CLONE_REF}"
          git -C "${CLONE_DIR}" checkout -q FETCH_HEAD
        fi
        echo "Checked out ${CLONE_URL} at ${CLONE_REF} ($(git -C "${CLONE_DIR}" rev-parse HEAD)) into ${CLONE_DIR}"
        '''
    }
}
