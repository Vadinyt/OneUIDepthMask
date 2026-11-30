import hashlib,json,sys,tempfile,unittest,zipfile
from pathlib import Path
from PIL import Image,ImageDraw
sys.path.insert(0,str(Path(__file__).resolve().parents[1]))
from make_pack import make_pack

class PackTests(unittest.TestCase):
    def test_dynamic_dedup_and_identity(self):
        with tempfile.TemporaryDirectory() as d:
            p=Path(d); src=p/'source.mp4';src.write_bytes(b'fixture only')
            info=p/'timeline.json'; info.write_text(json.dumps({'width':32,'height':32,'durationUs':100000,'ptsUs':[0,33333,66667],'sha256':hashlib.sha256(src.read_bytes()).hexdigest()}))
            for i in range(2):
                im=Image.new('RGBA',(32,32),(255,255,255,0));ImageDraw.Draw(im).rectangle((i*5,0,i*5+10,20),fill=(255,255,255,255));im.save(p/f'{i}.png')
            out=p/'pack.zip';make_pack(info,src,[p/'0.png',p/'1.png'],out,[0,1,0])
            with zipfile.ZipFile(out) as z:
                self.assertEqual(z.read('timeline.tsv').decode(),'0\t0\n33333\t1\n66667\t0\n'); self.assertEqual(len(z.namelist()),4)
                self.assertIsNone(z.testzip())
            src.write_bytes(b'other source')
            with self.assertRaises(ValueError):make_pack(info,src,[p/'0.png'],out)
    def test_reject_opaque(self):
        with tempfile.TemporaryDirectory() as d:
            p=Path(d); src=p/'source.mp4';src.write_bytes(b'fixture')
            info=p/'timeline.json'; info.write_text(json.dumps({'width':8,'height':8,'durationUs':1,'ptsUs':[0],'sha256':hashlib.sha256(src.read_bytes()).hexdigest()}))
            Image.new('RGBA',(8,8),(255,255,255,255)).save(p/'opaque.png')
            with self.assertRaises(ValueError):make_pack(info,src,[p/'opaque.png'],p/'out.zip')
if __name__=='__main__':unittest.main()
