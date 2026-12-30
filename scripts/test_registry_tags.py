import importlib.util
from pathlib import Path
import unittest
from unittest.mock import patch
from uuid import uuid4

spec = importlib.util.spec_from_file_location('tags', Path(__file__).resolve().parents[1] / 'backend/src/main/resources/registry-tags.py')
tags = importlib.util.module_from_spec(spec)
spec.loader.exec_module(tags)


class RegistryTagsTest(unittest.TestCase):
    def setUp(self):
        self.repo = 'infra-hub/' + str(uuid4())
        self.images = [dict(id=str(uuid4()), reference=f'localhost:5000/{self.repo}@sha256:' + char * 64,
                            remove=char == 'a', pending=False) for char in 'ab']
        self.inventory = {item['id']: item['reference'].split('@')[1] for item in self.images}
        self.deleted = []
        mock = patch.object(tags, 'request', self.request)
        mock.start()
        self.addCleanup(mock.stop)

    def request(self, method, path):
        if method == 'GET':
            return {'repositories': [self.repo]} if path.startswith('_catalog') else {'tags': list(self.inventory)}
        prefix = self.repo + '/manifests/'
        self.assertTrue(path.startswith(prefix))
        tag = path[len(prefix):]
        if method == 'HEAD':
            return self.inventory[tag]
        self.assertEqual(method, 'DELETE')
        self.deleted.append(tag)
        del self.inventory[tag]

    def test_removes_only_selected_tag_then_verifies_kept_tags(self):
        tags.reconcile(self.images, 'check')
        self.assertFalse(self.deleted)
        tags.reconcile(self.images, 'remove')
        tags.reconcile(self.images, 'verify')
        self.assertEqual(self.deleted, [self.images[0]['id']])
        self.images[0]['pending'] = True
        tags.reconcile(self.images, 'remove')
        self.assertEqual(len(self.deleted), 1)

    def test_changed_digest_or_missing_protected_image_aborts_before_mutations(self):
        kept = self.images[1]['id']
        self.inventory[kept] = 'sha256:' + 'd' * 64
        with self.assertRaises(ValueError):
            tags.reconcile(self.images, 'remove')
        del self.inventory[kept]
        with self.assertRaises(ValueError):
            tags.reconcile(self.images, 'remove')
        self.assertFalse(self.deleted)

    def test_foreign_content_aborts_before_mutations(self):
        self.inventory['latest'] = self.inventory[self.images[0]['id']]
        with self.assertRaises(ValueError):
            tags.reconcile(self.images, 'remove')
        self.repo = 'external/other'
        with self.assertRaises(ValueError):
            tags.reconcile(self.images, 'remove')
        self.assertFalse(self.deleted)
