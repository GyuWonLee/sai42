import hashlib
import importlib.util
import io
import json
import pathlib
import tarfile
import tempfile
import unittest
import zipfile

spec=importlib.util.spec_from_file_location('receiver',pathlib.Path(__file__).parents[1]/'receive.py')
receiver=importlib.util.module_from_spec(spec);spec.loader.exec_module(receiver)

class ReceiveTests(unittest.TestCase):
    def meta(self,data=b'jar'):
        return {'version':1,'project':'s15-final/S15P31A509','branch':'backend','protected':True,
                'commit':'a'*40,'pipeline':'123','job':'456','jar_sha256':hashlib.sha256(data).hexdigest()}

    def archive(self,metadata=None,data=b'jar',extra=False,symlink=False,oversize=False):
        out=io.BytesIO()
        with tarfile.open(fileobj=out,mode='w') as archive:
            content=json.dumps(metadata if metadata is not None else self.meta(data)).encode()
            info=tarfile.TarInfo('metadata.json');info.size=len(content);archive.addfile(info,io.BytesIO(content))
            info=tarfile.TarInfo('app.jar')
            if symlink:
                info.type=tarfile.SYMTYPE;info.linkname='/etc/passwd';archive.addfile(info)
            elif oversize:
                info.size=receiver.MAX_JAR+1;archive.addfile(info)
            else:
                info.size=len(data);archive.addfile(info,io.BytesIO(data))
            if extra:
                info=tarfile.TarInfo('extra.sh');info.size=1;archive.addfile(info,io.BytesIO(b'x'))
        out.seek(0);return out

    def test_valid_archive_and_digest(self):
        with tempfile.TemporaryDirectory() as directory:
            folder=pathlib.Path(directory)
            meta=receiver.incoming(self.archive(),folder)
            self.assertEqual(meta['commit'],'a'*40)
            self.assertEqual((folder/'app.jar').read_bytes(),b'jar')

    def test_wrong_project_branch_or_unprotected_ref(self):
        for name,value in [('project','other/project'),('branch','feature'),('protected',False),('protected','true')]:
            with self.subTest(name=name,value=value):
                data=self.meta();data[name]=value
                with self.assertRaises(ValueError):receiver.manifest(data)

    def test_command_injection_identifiers_rejected(self):
        for name,value in [('commit','a'*39+';'),('pipeline','12;id'),('job','../../x'),('jar_sha256','g'*64)]:
            data=self.meta();data[name]=value
            with self.assertRaises(ValueError):receiver.manifest(data)

    def test_digest_mismatch_rejected(self):
        metadata=self.meta();metadata['jar_sha256']='b'*64
        with tempfile.TemporaryDirectory() as folder,self.assertRaises(ValueError):
            receiver.incoming(self.archive(metadata=metadata),pathlib.Path(folder))

    def test_additional_member_rejected(self):
        with tempfile.TemporaryDirectory() as folder,self.assertRaises(ValueError):
            receiver.incoming(self.archive(extra=True),pathlib.Path(folder))

    def test_symlink_rejected(self):
        with tempfile.TemporaryDirectory() as folder,self.assertRaises(ValueError):
            receiver.incoming(self.archive(symlink=True),pathlib.Path(folder))

    def test_oversized_jar_rejected_before_read(self):
        with tempfile.TemporaryDirectory() as folder,self.assertRaises(ValueError):
            receiver.incoming(self.archive(oversize=True),pathlib.Path(folder))

    def make_jar(self,path,name):
        with zipfile.ZipFile(path,'w') as archive:
            archive.writestr('BOOT-INF/classes/application.yml','spring: {}')
            archive.writestr('BOOT-INF/classes/db/migration/'+name,'SELECT 1;')

    def test_only_versioned_migrations_extracted(self):
        with tempfile.TemporaryDirectory() as directory:
            folder=pathlib.Path(directory);self.make_jar(folder/'app.jar','V20261028_01__test.sql')
            self.assertEqual(receiver.migrations(folder/'app.jar',folder/'migrations'),1)
            self.assertEqual((folder/'migrations/V20261028_01__test.sql').read_text(),'SELECT 1;')

    def test_migration_path_traversal_rejected(self):
        with tempfile.TemporaryDirectory() as directory:
            folder=pathlib.Path(directory);self.make_jar(folder/'app.jar','../outside.sql')
            with self.assertRaises(ValueError):receiver.migrations(folder/'app.jar',folder/'migrations')
            self.assertFalse((folder/'outside.sql').exists())

    def test_non_boot_jar_rejected(self):
        with tempfile.TemporaryDirectory() as directory:
            folder=pathlib.Path(directory)
            with zipfile.ZipFile(folder/'app.jar','w') as archive:archive.writestr('other','data')
            with self.assertRaises(ValueError):receiver.migrations(folder/'app.jar',folder/'migrations')

if __name__=='__main__':unittest.main()
