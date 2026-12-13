"""Remove only generated, idle refs, conditional on their original commit."""
from datetime import datetime, timedelta, timezone
import json
import os
import re
import subprocess
from urllib.parse import urlencode

REPO = 'HeWeiNianChu/Hukori'
REPO_ID = 1494708194
OWNER_ID = 73738141
BASE = 'repos/' + REPO
BRANCH = re.compile('build/[0-9a-f]{32}')
DELETE = '''mutation($input: UpdateRefsInput!) {
  updateRefs(input: $input) { clientMutationId }
}'''


def delete_ref(api, env, branch, sha, *, run_id=None, cutoff=None):
    if not BRANCH.fullmatch(branch) or not re.fullmatch('[0-9a-f]{40}', sha) or sha == '0' * 40:
        raise ValueError('Not a temporary build ref')
    if (cutoff is None) == (run_id is None):
        raise ValueError('Expected one cleanup mode')
    repo = api(BASE)
    if (repo['id'] != REPO_ID or repo['full_name'] != REPO or repo['owner']['id'] != OWNER_ID
            or repo['default_branch'] != 'main'):
        raise ValueError('Unexpected repository')
    commit = api(f'{BASE}/git/commits/{sha}')
    if commit['sha'] != sha or commit['message'].strip() != 'Build reviewed Hukori sources on ' + branch:
        return False
    query = urlencode({'branch': branch, 'per_page': 100})
    listing = api(f'{BASE}/actions/runs?{query}')
    runs = listing['workflow_runs']
    if len(runs) != listing['total_count'] or any(r['status'] != 'completed' for r in runs):
        return False
    if run_id is not None and not any(r['id'] == run_id and r['head_sha'] == sha and
                                      r['head_branch'] == branch and r['conclusion'] == 'success' for r in runs):
        return False
    if cutoff is not None:
        dates = [commit['committer']['date'], *(r['updated_at'] for r in runs)]
        if any(datetime.fromisoformat(d.replace('Z', '+00:00')) >= cutoff for d in dates):
            return False
    if api(f'{BASE}/git/ref/heads/{branch}')['object']['sha'] != sha:
        return False
    # updateRefs compares beforeOid on GitHub, including races after the GET.
    change = {'name': 'refs/heads/' + branch, 'beforeOid': sha, 'afterOid': '0' * 40}
    payload = {'query': DELETE, 'variables': {'input': {'repositoryId': repo['node_id'], 'refUpdates': [change]}}}
    response = subprocess.check_output(['gh', 'api', '--hostname', 'github.com', 'graphql', '--input', '-'],
                                       input=json.dumps(payload).encode(), env=env, timeout=60)
    if not json.loads(response).get('data', {}).get('updateRefs'):
        raise ValueError('GitHub did not confirm ref deletion')
    return True


def main():
    if (os.environ.get('GITHUB_REPOSITORY') != REPO or os.environ.get('GITHUB_REF') != 'refs/heads/main'
            or os.environ.get('GITHUB_EVENT_NAME') != 'schedule'):
        raise ValueError('Cleanup is restricted to the default branch schedule')

    def api(path):
        return json.loads(subprocess.check_output(['gh', 'api', path], timeout=60))

    cutoff = datetime.now(timezone.utc) - timedelta(hours=24)
    for ref in api(f'{BASE}/git/matching-refs/heads/build/'):
        branch = ref['ref'].removeprefix('refs/heads/')
        if BRANCH.fullmatch(branch) and delete_ref(api, os.environ, branch, ref['object']['sha'], cutoff=cutoff):
            print('Expired', branch)


if __name__ == '__main__':
    main()
