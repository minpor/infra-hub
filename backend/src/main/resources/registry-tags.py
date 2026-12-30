"""Runs inside the dedicated registry network namespace. Only tag DELETE is allowed."""
from http.client import HTTPConnection
import json
import re
import sys

UUID = r'[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}'
ACCEPT = ', '.join(('application/vnd.oci.image.index.v1+json', 'application/vnd.oci.image.manifest.v1+json',
                    'application/vnd.docker.distribution.manifest.list.v2+json', 'application/vnd.docker.distribution.manifest.v2+json'))


def request(method, path):
    conn = HTTPConnection('127.0.0.1', 5000, timeout=10)
    try:
        conn.request(method, '/v2/' + path, headers={'Accept': ACCEPT})
        response = conn.getresponse()
        if response.status != (202 if method == 'DELETE' else 200) or response.getheader('Link'):
            raise RuntimeError(f'Unexpected registry response ({response.status}) or incomplete listing')
        if method == 'HEAD':
            return response.getheader('Docker-Content-Digest')
        if method == 'GET':
            return json.loads(response.read(4 * 1024 * 1024))
    finally:
        conn.close()


def reconcile(images, mode):
    # Verify the full inventory before the first mutation. Unknown repositories or
    # tags mean this is not an exclusive Hub registry. Reject truncated listings.
    tags = set()
    for repo in request('GET', '_catalog?n=1000')['repositories']:
        if not re.fullmatch('infra-hub/' + UUID, repo):
            raise ValueError('Unexpected repository')
        for tag in request('GET', repo + '/tags/list?n=10000')['tags'] or []:
            tags.add((repo, tag))
    removals = []
    for image in images:
        repo, digest = image['reference'].removeprefix('localhost:5000/').split('@')
        tag = image['id']
        if not re.fullmatch('infra-hub/' + UUID, repo) or not re.fullmatch(UUID, tag):
            raise ValueError('Invalid image reference')
        if (repo, tag) not in tags:
            if image['pending'] or (mode == 'verify' and image['remove']):
                continue
            raise ValueError('Missing expected tag')
        tags.remove((repo, tag))
        path = repo + '/manifests/' + tag
        if request('HEAD', path) != digest:
            raise ValueError('Tag digest mismatch')
        if image['remove']:
            removals.append(path)
    if tags or (mode == 'verify' and removals):
        raise ValueError('Unexpected tags')
    if mode == 'remove':
        for path in removals:
            request('DELETE', path)


if __name__ == '__main__':
    reconcile(json.load(sys.stdin), sys.argv[1])
