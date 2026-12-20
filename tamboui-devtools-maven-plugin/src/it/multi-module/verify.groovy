def log = new File(basedir, 'build.log').text
assert log.contains('Skipping parent: pom packaging')
assert log.contains('Skipping lib: it.app.App is not in this module')
assert log.contains('IT app says hello from lib')
assert !log.contains('IT lib main must not run')
assert new File(basedir, 'app/target/tamboui-dev/dev.log').exists()
// The library's filtered resources must be left out of the watch, as the app module's would be.
def libResources = new File(basedir, 'lib/src/main/resources').canonicalPath
assert log.contains("Resources in ${libResources} are filtered")
def watching = new File(basedir, 'app/target/tamboui-dev/dev.log').readLines().find { it.contains('watching') }
assert watching != null && !watching.contains(libResources) : watching
// A source root the library's build adds (build-helper) is compiled on save as well.
assert watching.contains(new File(basedir, 'lib/src/extra/java').canonicalPath) : watching
