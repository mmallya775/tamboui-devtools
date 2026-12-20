def log = new File(basedir, 'build.log').text
// the session compiles the saved file with Lombok, then hot-swaps it into the running app
assert log.contains('IT compile status: OK')
assert log.contains('IT greet: v2 lombok')
// processors write generated sources next to the build's, not into the classes directory
assert !new File(basedir, 'target/classes/it/lombok/Greeter.java').exists()

// One-time JVM warnings of processors (Lombok uses sun.misc.Unsafe) must be printed before the
// app owns the terminal, not onto its screen. The second invocation (the run goal) starts after
// "Nothing to compile"; the compile invocation before it prints the same warning for Maven itself.
def run = log.substring(log.indexOf('Nothing to compile'))
def started = run.indexOf('IT app started')
assert started >= 0
def warning = run.indexOf('sun.misc.Unsafe')
assert warning < started : 'a processor warning was printed after the app started'
