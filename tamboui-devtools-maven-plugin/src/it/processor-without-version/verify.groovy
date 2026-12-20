def log = new File(basedir, 'build.log').text
assert log.contains('No version for annotation processor path org.projectlombok:lombok (neither in the path nor in dependencyManagement)')
assert !log.contains('Starting it.lombok.App')
