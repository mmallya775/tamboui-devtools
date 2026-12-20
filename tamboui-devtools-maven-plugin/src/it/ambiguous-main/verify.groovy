def log = new File(basedir, 'build.log').text
assert log.contains('No main class configured, and several found: it.two.First, it.two.Second.')
assert log.contains('-Dtamboui.mainClass=com.example.App')
assert !log.contains(' ran')
