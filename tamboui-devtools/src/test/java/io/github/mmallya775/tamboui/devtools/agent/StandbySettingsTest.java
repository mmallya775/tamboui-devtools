package io.github.mmallya775.tamboui.devtools.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

/** Which settings count as changed by the app (then a standby JVM doesn't initialize classes ahead). */
class StandbySettingsTest {

    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    void propertiesTheLauncherSetsAfterTheAgentStartedAreNotSettingsOfTheApp() {
        String before = System.getProperty("apple.awt.application.name");
        try {
            System.setProperty("apple.awt.application.name", "Main");
            assertFalse(Standby.settings().containsKey("property apple.awt.application.name"));
        } finally {
            if (before == null) {
                System.clearProperty("apple.awt.application.name");
            } else {
                System.setProperty("apple.awt.application.name", before);
            }
        }
    }

    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    void otherPropertiesAre() {
        try {
            System.setProperty("standby.settings.test", "x");
            assertEquals("x", Standby.settings().get("property standby.settings.test"));
        } finally {
            System.clearProperty("standby.settings.test");
        }
    }
}
