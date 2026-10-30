package com.example.ocp;

import java.util.Set;
import java.util.regex.Pattern;

/** The "Validate inputs" stage of the pipeline. */
final class NamespaceNames {

    private static final Pattern DNS_1123_LABEL = Pattern.compile("^[a-z0-9]([-a-z0-9]*[a-z0-9])?$");
    private static final Set<String> RESERVED = Set.of("default", "kube-system", "kube-public", "openshift");

    private NamespaceNames() {
    }

    /** @return null when valid, otherwise the reason it is rejected. */
    static String validate(String name) {
        if (name == null || name.trim().isEmpty()) {
            return "namespace is required";
        }
        if (name.length() > 63 || !DNS_1123_LABEL.matcher(name).matches()) {
            return "'" + name + "' is not a valid DNS-1123 label (lowercase alphanumerics and '-', max 63 chars)";
        }
        if (RESERVED.contains(name) || name.startsWith("openshift-") || name.startsWith("kube-")) {
            return "refusing to touch reserved namespace '" + name + "'";
        }
        return null;
    }
}
