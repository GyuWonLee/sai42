import os,pathlib,tarfile,tempfile,unittest
from package_source import package

class Package(unittest.TestCase):
    def test_required_runner_fixture_is_packaged_and_other_examples_are_excluded(self):
        with tempfile.TemporaryDirectory() as d:
            root=pathlib.Path(d);fixtures=root/'ai-lab/ci/fixtures';fixtures.mkdir(parents=True)
            required=fixtures/'runner-config.toml.example'
            required.write_text('concurrent = 1\n',encoding='utf-8')
            (fixtures/'unused.toml.example').write_text('example only\n',encoding='utf-8')
            archive=root/'source.tar'
            self.assertEqual(package(root,archive,['ai-lab/ci/fixtures']),1)
            with tarfile.open(archive) as t:
                self.assertEqual(t.getnames(),['ai-lab/ci/fixtures/runner-config.toml.example'])
                self.assertEqual(t.extractfile(t.getnames()[0]).read(),required.read_bytes())

    def test_source_is_reproducible_and_runtime_is_excluded(self):
        with tempfile.TemporaryDirectory() as d:
            root=pathlib.Path(d);source=root/'src';source.mkdir();(source/'app.py').write_text('pass\n')
            cache=source/'__pycache__';cache.mkdir();(cache/'x.pyc').write_bytes(b'not source')
            one=root/'one.tar';two=root/'two.tar';self.assertEqual(package(root,one,['src']),1)
            package(root,two,['src']);self.assertEqual(one.read_bytes(),two.read_bytes())
            with tarfile.open(one) as t:self.assertEqual(t.getnames(),['src/app.py'])
    def test_private_files_and_links_stop_packaging(self):
        for name in ('key.pem','.env','db.sqlite'):
            with self.subTest(name=name),tempfile.TemporaryDirectory() as d:
                root=pathlib.Path(d);s=root/'src';s.mkdir();(s/name).write_text('synthetic')
                with self.assertRaises(ValueError):package(root,root/'out.tar',['src'])
        if os.name!='nt':
            with tempfile.TemporaryDirectory() as d:
                root=pathlib.Path(d);s=root/'src';s.mkdir();(s/'link.py').symlink_to('/etc/passwd')
                with self.assertRaises(ValueError):package(root,root/'out.tar',['src'])

if __name__=='__main__':unittest.main()
