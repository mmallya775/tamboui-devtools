def log = new File(basedir, 'build.log').text
// the session compiles the saved file with Lombok, then hot-swaps it into the running app
assert log.contains('IT compile status: OK')
assert log.contains('IT greet: v2 lombok')
// processors write generated sources next to the build's, not into the classes directory
assert !new File(basedir, 'target/classes/it/lombok/Greeter.java').exists()
