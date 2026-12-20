def log = new File(basedir, 'build.log').text
assert log.contains('Skipping parent: pom packaging')
assert log.contains('Skipping lib: it.app.App is not in this module')
assert log.contains('IT app says hello from lib')
assert !log.contains('IT lib main must not run')
assert new File(basedir, 'app/target/tamboui-dev/dev.log').exists()
