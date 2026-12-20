package io.github.mmallya775.tamboui.devtools.agent;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Reports, once per feature, that the app's TamboUI lacks a class or method the agent was built
 * against ({@link LinkageError}). The feature is then skipped; the app keeps running.
 */
final class LinkageProblems {

    private static volatile AgentLogger log = message -> {};
    private static final Set<String> REPORTED = ConcurrentHashMap.newKeySet();

    private LinkageProblems() {}

    static void setLogger(AgentLogger logger) {
        log = logger;
    }

    static void report(String feature, Throwable problem) {
        if (REPORTED.add(feature)) {
            log.info(feature + " unavailable with this TamboUI version: " + problem);
        }
    }
}
