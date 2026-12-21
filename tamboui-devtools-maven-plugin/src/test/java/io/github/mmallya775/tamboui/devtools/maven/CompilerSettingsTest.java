package io.github.mmallya775.tamboui.devtools.maven;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.StringReader;
import java.util.List;
import java.util.Properties;
import org.apache.maven.model.Plugin;
import org.apache.maven.model.PluginExecution;
import org.codehaus.plexus.util.xml.Xpp3Dom;
import org.codehaus.plexus.util.xml.Xpp3DomBuilder;
import org.junit.jupiter.api.Test;

class CompilerSettingsTest {

    @Test
    void readsTheCompilerPluginConfiguration() throws Exception {
        Plugin plugin = plugin("""
            <configuration>
              <release>21</release>
              <parameters>true</parameters>
              <enablePreview>true</enablePreview>
              <compilerArgs><arg>-Xlint:all</arg><arg>-Werror</arg></compilerArgs>
            </configuration>\
            """);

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
        CompilerSettings s = CompilerSettings.from(
                plugin("<configuration><enablePreview>true</enablePreview></configuration>"), new Properties());
        assertEquals(Integer.toString(Runtime.version().feature()), s.release());
    }

    @Test
    void nothingConfiguredMeansNoOptions() {
        CompilerSettings s = CompilerSettings.from(null, new Properties());
        assertNull(s.release());
        assertFalse(s.enablePreview());
        assertTrue(s.javacArgs().isEmpty());
    }

    @Test
    void readsEncodingFromTheCompilerThenTheProperties() throws Exception {
        Properties p = new Properties();
        p.setProperty("project.build.sourceEncoding", "UTF-8");
        assertEquals("UTF-8", CompilerSettings.from(null, p).encoding());
        p.setProperty("maven.compiler.encoding", "UTF-16");
        assertEquals("UTF-16", CompilerSettings.from(null, p).encoding());
        assertEquals(
                "ISO-8859-1",
                CompilerSettings.from(plugin("<configuration><encoding>ISO-8859-1</encoding></configuration>"), p)
                        .encoding());
        assertNull(CompilerSettings.from(null, new Properties()).encoding());
    }

    @Test
    void readsAnnotationProcessorConfiguration() throws Exception {
        CompilerSettings s = CompilerSettings.from(plugin("""
            <configuration>
              <annotationProcessorPaths>
                <path>
                  <groupId>org.projectlombok</groupId>
                  <artifactId>lombok</artifactId>
                  <version>1.18.46</version>
                </path>
                <path>
                  <groupId>org.mapstruct</groupId>
                  <artifactId>mapstruct-processor</artifactId>
                  <classifier>all</classifier>
                  <exclusions>
                    <exclusion><groupId>x</groupId><artifactId>y</artifactId></exclusion>
                  </exclusions>
                </path>
              </annotationProcessorPaths>
              <annotationProcessors>
                <annotationProcessor>lombok.launch.AnnotationProcessorHider$AnnotationProcessor</annotationProcessor>
                <processor>org.mapstruct.ap.MappingProcessor</processor>
              </annotationProcessors>
              <generatedSourcesDirectory>/tmp/gen</generatedSourcesDirectory>
            </configuration>\
            """), new Properties());

        assertEquals(
                List.of(
                        new CompilerSettings.ProcessorPath(
                                "org.projectlombok", "lombok", "1.18.46", null, "jar", List.of()),
                        new CompilerSettings.ProcessorPath(
                                "org.mapstruct", "mapstruct-processor", null, "all", "jar", List.of("x:y"))),
                s.processorPaths());
        assertEquals("/tmp/gen", s.generatedSourcesDirectory());
        assertTrue(s.annotationProcessing());
        assertEquals(
                List.of(
                        "-processor",
                        "lombok.launch.AnnotationProcessorHider$AnnotationProcessor,org.mapstruct.ap.MappingProcessor"),
                s.javacArgs());
    }

    @Test
    void procOption() throws Exception {
        CompilerSettings none =
                CompilerSettings.from(plugin("<configuration><proc>none</proc></configuration>"), new Properties());
        assertEquals(List.of("-proc:none"), none.javacArgs());
        assertFalse(none.annotationProcessing());

        Properties p = new Properties();
        p.setProperty("maven.compiler.proc", "full");
        CompilerSettings full = CompilerSettings.from(null, p);
        assertEquals(List.of("-proc:full"), full.javacArgs());
        assertTrue(full.annotationProcessing());

        assertFalse(CompilerSettings.from(null, new Properties()).annotationProcessing());
    }

    @Test
    void procNoneWinsOverProcessorPaths() throws Exception {
        CompilerSettings s = CompilerSettings.from(plugin("""
            <configuration>
              <proc>none</proc>
              <annotationProcessorPaths>
                <path><groupId>g</groupId><artifactId>a</artifactId><version>1</version></path>
              </annotationProcessorPaths>
            </configuration>\
            """), new Properties());
        assertFalse(s.annotationProcessing());
    }

    @Test
    void readsTheOldSingleStringCompilerArgument() throws Exception {
        Plugin plugin = plugin("<configuration><compilerArgument>  -Xlint:unchecked   -Xmaxerrs 5"
                + " </compilerArgument></configuration>");

        assertEquals(
                List.of("-Xlint:unchecked", "-Xmaxerrs", "5"),
                CompilerSettings.from(plugin, new Properties()).javacArgs());
    }

    @Test
    void readsEveryPartOfAProcessorPathAndSkipsIncompleteOnes() throws Exception {
        Plugin plugin = plugin("""
            <configuration>
              <annotationProcessorPaths>
                <path><artifactId>no-group</artifactId><version>1</version></path>
                <path>
                  <groupId>g</groupId><artifactId>a</artifactId><version>2</version>
                  <classifier>jdk11</classifier><type>zip</type>
                  <exclusions>
                    <exclusion><groupId>x</groupId><artifactId>y</artifactId></exclusion>
                    <exclusion><groupId>z</groupId><artifactId>*</artifactId></exclusion>
                  </exclusions>
                </path>
              </annotationProcessorPaths>
            </configuration>\
            """);

        CompilerSettings s = CompilerSettings.from(plugin, new Properties());

        assertTrue(s.annotationProcessing());
        assertEquals(
                List.of(new CompilerSettings.ProcessorPath("g", "a", "2", "jdk11", "zip", List.of("x:y", "z:*"))),
                s.processorPaths());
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
