def log = new File(basedir, 'build.log').text
def devLog = new File(basedir, 'target/tamboui-dev/dev.log').text

// -Dexec.mainClass on the command line wins over the pom's property
assert log.contains('IT args=[--name, hello world, single quoted, C:\\dir\\file]')
assert !log.contains('IT wrong main class')
assert log.contains('IT jvm=from pom')
assert log.contains('IT jvm2=a b')
assert log.contains('IT env=env value')
assert log.contains('IT cwd=run-app')
assert log.contains('IT extra=from extra root')
assert log.contains('IT filtered=version 1.0')
assert log.contains('IT junit=false')

// roots added by other plugins are watched; filtered resources are not copied raw
def watching = devLog.readLines().find { it.contains('watching') }
assert watching.contains('src' + File.separator + 'extra' + File.separator + 'java')
assert watching.contains('src' + File.separator + 'main' + File.separator + 'resources')
assert !watching.contains('filtered')
assert log.contains('are filtered; changes there are not applied in dev mode')
