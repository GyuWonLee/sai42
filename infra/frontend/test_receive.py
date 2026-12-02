import hashlib,io,json,pathlib,tarfile,tempfile,unittest
import receive

def archive(meta,blob,name='site.tar.gz'):
    out=io.BytesIO()
    with tarfile.open(fileobj=out,mode='w') as t:
        for n,b in [('metadata.json',json.dumps(meta).encode()),(name,blob)]:
            m=tarfile.TarInfo(n);m.size=len(b);t.addfile(m,io.BytesIO(b))
    out.seek(0);return out

class Receiver(unittest.TestCase):
    def meta(self,blob=b'static'):
        return dict(version=1,project='s15-final/S15P31A509',branch='frontend',protected=True,commit='a'*40,pipeline='1',job='2',artifact_sha256=hashlib.sha256(blob).hexdigest())
    def test_valid_manifest_and_digest(self):
        with tempfile.TemporaryDirectory() as d:self.assertEqual(receive.incoming(archive(self.meta(),b'static'),pathlib.Path(d))['branch'],'frontend')
    def test_wrong_scope_and_unprotected_rejected(self):
        for change in ({'branch':'backend'},{'protected':False},{'commit':'../escape'}):
            with self.subTest(change=change),self.assertRaises(ValueError):receive.manifest(self.meta()|change)
    def test_wrong_hash_or_member_rejected(self):
        for blob,name in [(b'changed','site.tar.gz'),(b'static','app.jar')]:
            with self.subTest(name=name),tempfile.TemporaryDirectory() as d,self.assertRaises(ValueError):receive.incoming(archive(self.meta(),blob,name),pathlib.Path(d))
    def test_archive_escape_and_symlink_rejected(self):
        for name,kind in [('../escape',tarfile.REGTYPE),('/tmp/escape',tarfile.REGTYPE),('link',tarfile.SYMTYPE)]:
            with self.subTest(name=name),tempfile.TemporaryDirectory() as d:
                p=pathlib.Path(d);f=p/'a.tar.gz'
                with tarfile.open(f,'w:gz') as t:
                    m=tarfile.TarInfo(name);m.type=kind;m.linkname='/etc/passwd';t.addfile(m)
                with self.assertRaises(ValueError):receive.unpack(f,p/'site')

if __name__=='__main__':unittest.main()
