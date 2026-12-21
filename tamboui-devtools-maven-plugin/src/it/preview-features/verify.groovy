def log = new File(basedir, 'build.log').text
// Text uses a preview feature: the app's JVM needed --enable-preview to load it (else
// UnsupportedClassVersionError), and the session's javac needed it to compile the edit
assert log.contains('IT preview app started: v1 42')
assert log.contains('IT compile status: OK')
assert new File(basedir, 'target/tamboui-dev/jvm.args').text.contains('"--enable-preview"')
