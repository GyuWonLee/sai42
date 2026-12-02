import io,json,pathlib,sys,tarfile,tempfile,unittest
from dispatch import dispatch

def source(branch,component=None):
    out=io.BytesIO();meta={'branch':branch}
    if component:meta['component']=component
    with tarfile.open(fileobj=out,mode='w') as t:
        for name,data in [('metadata.json',json.dumps(meta).encode()),('payload',b'x'*32768)]:
            m=tarfile.TarInfo(name);m.size=len(data);t.addfile(m,io.BytesIO(data))
    out.seek(0);return out

class Dispatch(unittest.TestCase):
    def test_whole_archive_reaches_each_raw_child_descriptor(self):
        with tempfile.TemporaryDirectory() as d:
            target=pathlib.Path(d)/'child'
            target.write_text('#!'+sys.executable+'\n'+'''
import json,sys,tarfile
with tarfile.open(fileobj=sys.stdin.buffer,mode='r|') as t:
 m=t.next(); assert m.name=='metadata.json'; json.load(t.extractfile(m))
 m=t.next(); assert m.name=='payload'; assert t.extractfile(m).read()==b'x'*32768
 assert t.next() is None
''');target.chmod(0o755)
            for branch,component in [('backend',None),('frontend',None),('backend','ai')]:
                route='ai' if component else branch
                with self.subTest(route=route):self.assertEqual(dispatch(source(branch,component),{route:str(target)}),0)
    def test_unknown_scope_is_rejected_before_any_child(self):
        with self.assertRaises(ValueError):dispatch(source('unknown'),{})

if __name__=='__main__':unittest.main()
