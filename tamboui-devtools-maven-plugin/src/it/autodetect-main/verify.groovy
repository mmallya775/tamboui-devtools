def log = new File(basedir, 'build.log').text
assert log.contains('Main class: it.auto.Main (the only one found')
assert log.contains('IT auto-detected main ran')
