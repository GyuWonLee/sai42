import hashlib,io,json,pathlib,tarfile,tempfile,unittest
import receive

def stream(meta,blob,name='source.tar'):
    f=io.BytesIO()
    with tarfile.open(fileobj=f,mode='w') as t:
        for key,value in [('metadata.json',json.dumps(meta).encode()),(name,blob)]:
            m=tarfile.TarInfo(key);m.size=len(value);t.addfile(m,io.BytesIO(value))
    f.seek(0);return f

class Receiver(unittest.TestCase):
    def meta(self):return dict(version=1,project='s15-final/S15P31A509',branch='backend',component='ai',protected=True,commit='a'*40,pipeline='1',job='2',artifact_sha256=hashlib.sha256(b'source').hexdigest())
    def test_valid_manifest_and_digest(self):
        with tempfile.TemporaryDirectory() as d:self.assertEqual(receive.incoming(stream(self.meta(),b'source'),pathlib.Path(d))['component'],'ai')
    def test_wrong_scope_rejected(self):
        for change in ({'branch':'frontend'},{'protected':False},{'component':'backend'},{'commit':'../escape'}):
            with self.subTest(change=change),self.assertRaises(ValueError):receive.manifest(self.meta()|change)
    def test_wrong_hash_or_member_rejected(self):
        for blob,name in [(b'wrong','source.tar'),(b'source','app.jar')]:
            with self.subTest(name=name),tempfile.TemporaryDirectory() as d,self.assertRaises(ValueError):receive.incoming(stream(self.meta(),blob,name),pathlib.Path(d))
    def test_paths_links_and_private_files_rejected(self):
        for name,kind in [('../escape',tarfile.REGTYPE),('ai-lab/key.pem',tarfile.REGTYPE),('ai-lab/.env',tarfile.REGTYPE),('ai-lab/link',tarfile.SYMTYPE)]:
            with self.subTest(name=name),tempfile.TemporaryDirectory() as d:
                p=pathlib.Path(d);f=p/'source.tar'
                with tarfile.open(f,'w') as t:
                    m=tarfile.TarInfo(name);m.type=kind;m.linkname='/etc/passwd';t.addfile(m)
                with self.assertRaises(ValueError):receive.unpack(f,p/'release')

if __name__=='__main__':unittest.main()
