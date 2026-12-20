package cloud.mallya.tamboui.devtools.maven;

import org.apache.maven.model.Plugin;
import org.apache.maven.model.PluginExecution;
import org.codehaus.plexus.util.xml.Xpp3Dom;
import org.codehaus.plexus.util.xml.Xpp3DomBuilder;
import org.junit.jupiter.api.Test;

import java.io.StringReader;
import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CompilerSettingsTest {

    @Test
    void readsTheCompilerPluginConfiguration() throws Exception {
        Plugin plugin = plugin("""
                <configuration>
                  <release>21</release>
                  <parameters>true</parameters>
                  <enablePreview>true</enablePreview>
                  <compilerArgs><arg>-Xlint:all</arg><arg>-Werror</arg></compilerArgs>
                </configuration>""");

        CompilerSettings s = CompilerSettings.from(plugin, new Properties());

        assertEquals("21", s.release());
        assertTrue(s.enablePreview());
        assertEquals(List.of("-parameters", "-Xlint:all", "-Werror", "--enable-preview"), s.javacArgs());
    }

    @Test
    void fallsBackToProperties() {
        Properties p = new Properties();
        p.setProperty("maven.compiler.source", "17");
        p.setProperty("maven.compiler.target", "17");
        p.setProperty("maven.compiler.parameters", "true");

        CompilerSettings s = CompilerSettings.from(null, p);

        assertNull(s.release());
        assertEquals(List.of("-source", "17", "-target", "17", "-parameters"), s.javacArgs());
    }

    @Test
    void defaultCompileExecutionOverridesPluginLevel() throws Exception {
        Plugin plugin = plugin("<configuration><release>17</release></configuration>");
        PluginExecution execution = new PluginExecution();
        execution.setId("default-compile");
        execution.setConfiguration(dom("<configuration><release>21</release></configuration>"));
        plugin.addExecution(execution);
        Properties p = new Properties();
        p.setProperty("maven.compiler.release", "11");

        assertEquals("21", CompilerSettings.from(plugin, p).release());
    }

    @Test
    void previewWithoutReleaseUsesTheRunningJdk() throws Exception {
        CompilerSettings s = CompilerSettings.from(plugin("<configuration><enablePreview>true</enablePreview></configuration>"),
                new Properties());
        assertEquals(Integer.toString(Runtime.version().feature()), s.release());
    }

    @Test
    void nothingConfiguredMeansNoOptions() {
        CompilerSettings s = CompilerSettings.from(null, new Properties());
        assertNull(s.release());
        assertFalse(s.enablePreview());
        assertTrue(s.javacArgs().isEmpty());
    }

    private static Plugin plugin(String configuration) throws Exception {
        Plugin plugin = new Plugin();
        plugin.setGroupId("org.apache.maven.plugins");
        plugin.setArtifactId("maven-compiler-plugin");
        plugin.setConfiguration(dom(configuration));
        return plugin;
    }

    private static Xpp3Dom dom(String xml) throws Exception {
        return Xpp3DomBuilder.build(new StringReader(xml));
    }
}
