import org.tdsfdw.CiSupport

def call(Map cfg = [:]) {
    List extraParams = cfg.get('extraParams', []) as List
    List extraTriggers = cfg.get('triggers', []) as List
    // Should match the fallback the Jenkinsfile uses to load this library
    String ciBuildRefDefault = cfg.ciBuildRefDefault?.toString()?.trim() ?: 'master'

    // Matrix checkboxes come from postgresql.properties shipped with this library (same ci-build ref the library
    // was loaded from), all ticked by default, so unneeded entries can simply be unticked.
    // Note: only builds started by a user honour these parameters; see runTdsFdwMatrix.
    Map props = CiSupport.parsePropertiesText(libraryResource('postgresql.properties'))
    List matrixParams = []
    matrixParams += checkboxParam('PG_VERS', CiSupport.splitList(props.get('SUPPORTEDPGVERS', '')),
        'PostgreSQL versions to test. Only used for builds started by a user')
    matrixParams += checkboxParam('DISTROS', CiSupport.splitList(props.get('SUPPORTEDDISTROS', '')),
        'Distros to test. Only used for builds started by a user')
    matrixParams += checkboxParam('IGNOREDCOMBINATIONS', CiSupport.splitList(props.get('IGNOREDCOMBINATIONS', '')),
        'Combinations (distro:pgver) to skip; untick to test them anyway. Only used for builds started by a user')

    // Choices from postgresql.properties; per-job defaults from the Jenkinsfile, else the file's *_DEFAULT
    List<String> minMessagesChoices = CiSupport.choicesWithDefaultFirst(
        CiSupport.splitList(props.get('POSTGRES_MIN_MESSAGES_CHOICES', '')),
        cfg.postgresMinMessagesDefault?.toString()?.trim() ?: props.get('POSTGRES_MIN_MESSAGES_DEFAULT', ''),
        'POSTGRES_MIN_MESSAGES'
    )
    List<String> msgHandlerChoices = CiSupport.choicesWithDefaultFirst(
        CiSupport.splitList(props.get('TDS_FDW_MSG_HANDLER_CHOICES', '')),
        cfg.tdsFdwMsgHandlerDefault?.toString()?.trim() ?: props.get('TDS_FDW_MSG_HANDLER_DEFAULT', ''),
        'TDS_FDW_MSG_HANDLER'
    )

    List baseParams = matrixParams + [
        string(
            name: 'CI_BUILD_REF',
            defaultValue: ciBuildRefDefault,
            description: 'Reference for ci-build repository (branch, tag, commit hash...). Also used to load the pipeline library'
        ),
        booleanParam(
            name: 'DEBUGGING',
            defaultValue: false,
            description: 'If enabled, show debugging information'
        ),
        choice(
            name: 'POSTGRES_MIN_MESSAGES',
            choices: minMessagesChoices,
            description: 'PostgreSQL client_min_messages level (first entry is this job\'s default)'
        ),
        choice(
            name: 'TDS_FDW_MSG_HANDLER',
            choices: msgHandlerChoices,
            description: 'Message handler for foreign server (first entry is this job\'s default)'
        ),
        booleanParam(
            name: 'DESTROY_CONTAINERS',
            defaultValue: true,
            description: 'Uncheck to leave Podman containers running after the build'
        )
    ]

    List jobProperties = [
        buildDiscarder(logRotator(
            daysToKeepStr: '31',
            numToKeepStr: '-1',
            artifactDaysToKeepStr: '31',
            artifactNumToKeepStr: '-1'
        )),
        parameters(baseParams + extraParams)
    ]

    if (extraTriggers) {
        jobProperties << pipelineTriggers(extraTriggers)
    }

    properties(jobProperties)
}

// Checkbox list (Extended Choice Parameter plugin), all items ticked by default.
// The build gets the ticked items as a comma-separated string. Returns no parameter when there are no items
// (e.g. no IGNOREDCOMBINATIONS): runTdsFdwMatrix then falls back to the file, which is empty as well.
private List checkboxParam(String name, List<String> items, String description) {
    if (!items) {
        return []
    }
    String joined = items.join(',')
    return [extendedChoice(
        name: name,
        type: 'PT_CHECKBOX',
        value: joined,
        defaultValue: joined,
        multiSelectDelimiter: ',',
        visibleItemCount: items.size(),
        quoteValue: false,
        saveJSONParameterToFile: false,
        description: description
    )]
}
