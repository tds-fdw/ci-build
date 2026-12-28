package org.tdsfdw

class CiSupport implements Serializable {

    static Map parsePropertiesText(String content) {
        Map props = [:]
        if (!content) {
            return props
        }
        content.readLines().each { String line ->
            String trimmed = line.trim()
            if (!trimmed || trimmed.startsWith('#')) {
                return
            }
            int idx = trimmed.indexOf('=')
            if (idx > 0) {
                String key = trimmed.substring(0, idx).trim()
                String val = trimmed.substring(idx + 1).trim()
                props[key] = val
            }
        }
        return props
    }

    static List<String> splitList(Object raw) {
        if (raw == null) {
            return []
        }
        return raw.toString()
            .split(/[,;\s]+/)
            .collect { it.trim() }
            .findAll { it }
    }

    // Jenkins choice parameters default to their first item: move defaultValue to the front, keep the rest in order
    static List<String> choicesWithDefaultFirst(List<String> choices, String defaultValue, String paramName) {
        if (!choices) {
            throw new IllegalArgumentException("${paramName}: no choices defined in postgresql.properties")
        }
        if (!choices.contains(defaultValue)) {
            throw new IllegalArgumentException("${paramName}: default '${defaultValue}' is not one of ${choices}")
        }
        return [defaultValue] + choices.findAll { it != defaultValue }
    }

    static String agentLabelForDistro(String distro) {
        return (distro == 'ubuntu24.04') ? 'x86_64-v1' : 'x86_64-v2'
    }
}
