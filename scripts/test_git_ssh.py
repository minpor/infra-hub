#!/usr/bin/env python3
import importlib.util
from pathlib import Path
import tempfile
import unittest

spec = importlib.util.spec_from_file_location('git_ssh', Path(__file__).resolve().parents[1] / 'deploy/git-ssh.py')
git_ssh = importlib.util.module_from_spec(spec)
spec.loader.exec_module(git_ssh)


class GitSshTest(unittest.TestCase):
    def test_allows_git_and_rejects_shell_traversal_and_symlink_escape(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            repo = root / 'owner/app.git'
            repo.mkdir(parents=True)
            (repo / 'HEAD').write_text('ref: refs/heads/main\n')
            self.assertEqual(git_ssh.repository_command("git-receive-pack 'owner/app.git'", root)[-1], str(repo))
            for command in ["sh -c id", "git-upload-pack '../private.git'", "git-upload-pack '/etc/repo.git'", "git-upload-pack 'owner/app.git'; id", "git-upload-pack owner/app.git --help", ""]:
                with self.assertRaises(ValueError):
                    git_ssh.repository_command(command, root)
            external = root / 'external'
            external.mkdir()
            alias = root / 'owner/alias.git'
            alias.symlink_to('/etc')
            with self.assertRaises(ValueError):
                git_ssh.repository_command('git-upload-pack owner/alias.git', root)


if __name__ == '__main__':
    unittest.main()
