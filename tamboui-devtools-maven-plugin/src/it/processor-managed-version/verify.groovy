def log = new File(basedir, 'build.log').text
// the processor path without a version was resolved through dependencyManagement, so the session
// compiles the saved file with Lombok and hot-swaps it into the running app
assert log.contains('IT compile status: OK')
assert log.contains('IT greet: v2 lombok')
