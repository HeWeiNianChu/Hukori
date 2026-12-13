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
PROPERTIES = {'hukoriAndroidTestSuite': {'all', *SUITES}, 'hukoriTestBuildType': {'debug', 'release'},
              'hukoriEditorReviewId': {'com.hewei.hukori.editorcheck',
                                       *(f'com.hewei.hukori.{part}.editorcheck' for part in SUITES.values())},
              'hukoriEditorReview': {'true'}, 'hukoriSignedReview': {'true'}}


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
    if not isinstance(props, dict) or any(v not in PROPERTIES.get(k, ()) for k, v in props.items()):
        raise ValueError('Unsupported public build property')
    if request['mode'] == 'delivery' and (props != DELIVERY['properties'] or not set(DELIVERY['tasks']) <= set(tasks)):
        raise ValueError('Incomplete delivery')
    return request
