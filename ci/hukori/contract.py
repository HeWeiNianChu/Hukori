"""The complete set of Gradle requests that may cross the public boundary."""
import re

DELIVERY = {'mode': 'delivery', 'tasks': [
    ':core-files:test', ':core-model:testDebugUnitTest', ':core-network:testDebugUnitTest',
    ':core-ui:testDebugUnitTest', ':app:testReleaseUnitTest', ':core-runtime:testDebugUnitTest',
    ':app:assembleRelease', ':app:lintRelease', ':test-target:assembleDebug'],
    'properties': {'hukoriTestBuildType': 'release'}}
SUITES = {'state-condition': 'stateui', 'gesture': 'gestureshewei', 'screen-tools': 'screentoolshewei',
          'execution-domain': 'domainnav'}
MODULES = frozenset('app core-files core-ipc core-model core-network core-runtime core-sql core-store '
                    'core-ui dialog-ui discovery engine-adapters hook-xposed screen-tools-ui '
                    'screen-tools-worker screenshot-ui test-target'.split())
APP = 'com.hewei.hukori'
# app/build.gradle.kts permits lowercase letters and digits in a single editor segment.
EDITOR_ID = re.compile(r'com\.hewei\.hukori(?:\.[a-z][a-z0-9]{0,47})?\.editorcheck')
REVIEWS = ('OwnedBackend', 'Capability', 'Frozen', 'Predictive', 'GestureSystem', 'CapabilityTextSystem',
           'ApplicationDirectory', 'ApplicationSetBenchmark', 'Editor', 'Signed')
PROPERTIES = {'hukoriAndroidTestSuite': {'all', *SUITES}, 'hukoriTestBuildType': {'debug', 'release'},
              'hukoriAndroidAbis': {'arm64-v8a'}, 'hukoriSqlAbis': {'arm64-v8a'},
              **{f'hukori{name}Review': {'true'} for name in REVIEWS}}


def packages(props):
    """Match defaultConfig overrides in app/build.gradle.kts, in declaration order."""
    owned = 'hukoriOwnedBackendReview' in props or 'hukoriCapabilityReview' in props
    package = APP + '.backendtest' if owned else APP
    if 'hukoriCapabilityReview' in props:
        package = APP + '.capabilitycheck'
    if 'hukoriFrozenReview' in props:
        package = APP + '.frozencheck'
    if props.get('hukoriEditorReview') == 'true':
        package = props.get('hukoriEditorReviewId', APP + '.editorcheck')
        if not isinstance(package, str) or not EDITOR_ID.fullmatch(package):
            raise ValueError('Unsupported editor package')
    elif 'hukoriEditorReviewId' in props:
        raise ValueError('Editor ID requires an editor review')
    if 'hukoriPredictiveReview' in props:
        package = APP + '.predictivecheck'
    suite = props.get('hukoriAndroidTestSuite', 'all')
    release = props.get('hukoriTestBuildType') == 'release'
    if suite != 'all' and (release or package != f'{APP}.{SUITES[suite]}.editorcheck'):
        raise ValueError('Scoped tests require their Debug editor package')
    system = {'hukoriGestureSystemReview', 'hukoriCapabilityTextSystemReview', 'hukoriApplicationDirectoryReview'} & props.keys()
    if system and (len(system) != 1 or owned or not release or package != APP or suite != 'all'):
        raise ValueError('Select one formal Release instrumentation suite')
    if 'hukoriApplicationSetBenchmarkReview' in props and (
            package != APP + '.applicationsetshewei.editorcheck' or not release or suite != 'all' or owned or
            'hukoriSignedReview' not in props):
        raise ValueError('The benchmark requires its signed Release editor package')
    if 'hukoriCapabilityTextSystemReview' in system:
        return package, APP + '.capabilitytextsystem.test'
    if 'hukoriApplicationDirectoryReview' in system:
        return package, APP + '.applicationdirectory.test'
    return package, package + '.test'


def validate(request):
    if set(request) != {'tasks', 'mode', 'properties'} or request['mode'] not in ('delivery', 'dev'):
        raise ValueError('Unsupported Android request')
    props, tasks = request['properties'], request['tasks']
    if not isinstance(tasks, list) or not tasks or len(tasks) > 64 or len(set(tasks)) != len(tasks):
        raise ValueError('Expected a unique task list')
    for task in tasks:
        match = re.fullmatch(r':([a-z-]+):(test(?:DebugUnitTest|ReleaseUnitTest)?|lint(?:Debug|Release)?|'
                             r'compile(?:Debug|Release)(?:Kotlin|JavaWithJavac)|assemble(?:Release|Debug)(?:AndroidTest)?)', task)
        if not match or match[1] not in MODULES:
            raise ValueError('Task not supported by public CI')
        if match[2].startswith('assemble') and task not in (':app:assembleDebug', ':app:assembleRelease',
                ':app:assembleDebugAndroidTest', ':app:assembleReleaseAndroidTest', ':test-target:assembleDebug'):
            raise ValueError('No reviewed output mapping for this task')
    if not isinstance(props, dict) or any(not isinstance(v, str) or
            (k != 'hukoriEditorReviewId' and v not in PROPERTIES.get(k, ())) for k, v in props.items()):
        raise ValueError('Unsupported public build property')
    package, _ = packages(props)
    for variant in ('Debug', 'Release'):
        if (f':app:assemble{variant}AndroidTest' in tasks and
                variant.lower() != props.get('hukoriTestBuildType', 'debug')):
            raise ValueError('Instrumentation build type mismatch')
    debug = {':app:assembleDebug', ':app:assembleDebugAndroidTest'} & set(tasks)
    if debug and 'hukoriSignedReview' in props:
        if package == APP:
            raise ValueError('Ordinary Debug builds cannot use the release certificate')
        if props.get('hukoriAndroidTestSuite', 'all') != 'all' and len(debug) != 2:
            raise ValueError('Both signed UI APKs are required')
    delivery_props = {k: v for k, v in props.items() if k not in ('hukoriAndroidAbis', 'hukoriSqlAbis')}
    if request['mode'] == 'delivery' and (delivery_props != DELIVERY['properties'] or not set(DELIVERY['tasks']) <= set(tasks)):
        raise ValueError('Incomplete delivery')
    return request


def parts(request):
    """Partition heavy mixed requests without changing the requested mode or tasks."""
    if request['mode'] == 'smoke':
        return {'scoped': request['tasks']}
    validate(request)
    tasks = request['tasks']
    if len(tasks) <= 3 and not any(t.startswith((':app:assemble', ':app:lint')) for t in tasks):
        return {'scoped': tasks}
    result = {'unit-tests': [], 'release-apks': [], 'lint-release': []}
    for task in tasks:
        name = task.rsplit(':', 1)[1]
        part = 'release-apks' if name.startswith('assemble') else 'lint-release' if name.startswith('lint') else 'unit-tests'
        result[part].append(task)
    groups = {name: group for name, group in result.items() if group}
    return groups if len(groups) > 1 else {'scoped': tasks}
