"""Progress accounting, including incomplete plans and failed transfers."""
import os
import sys
import unittest
from copy import deepcopy
sys.path.insert(0, os.path.dirname(os.path.dirname(__file__)))
from photosync.engine import Action, Entry
from photosync.progress import Progress, summarize

class ProgressTest(unittest.TestCase):
    def test_completed_pending_failed_and_separate_libraries(self):
        snapshots=[]
        p=Progress([("NAS","nas",None),("FoneSync (NAS)","nasfiles",None)],lambda data:snapshots.append(deepcopy(data)))
        self.assertFalse(summarize(p.data,"PhotoSync")["known"])
        L={"a":Entry("a",size=100),"b":Entry("b",size=200),"same":Entry("s",size=5)}
        R={"c":Entry("c",size=300),"same":Entry("s",size=5)}
        upload=Action("upload","a")
        delete=Action("delete_local","b")
        download=Action("download","c")
        p.plan("nas",L,R,[upload,delete,download])
        self.assertEqual(p.data["targets"]["nas"]["matching"],1)
        p.event("nas","begin",upload)
        p.event("nas","uploaded",upload,100)
        p.event("nas","done",upload)
        p.event("nas","error",delete)
        summary=summarize(p.data,"PhotoSync")
        self.assertEqual((summary["planned"],summary["completed"],summary["pending"],summary["failed"]),(3,1,1,1))
        self.assertEqual((summary["uploaded"],summary["upload_total"],summary["download_total"]),(100,100,300))
        self.assertEqual(summary["upload_files"],1)
        self.assertEqual(summarize(p.data,"FoneSync")["planned"],0)
        p.event("nas","downloaded",download,300)
        p.event("nas","done",download)
        p.finish_target("nas","error",errors=1)
        p.plan("nasfiles",{}, {}, [])
        p.finish_target("nasfiles","complete")
        p.finish()
        self.assertEqual(snapshots[-1]["status"],"incomplete")
        self.assertEqual(summarize(snapshots[-1],"PhotoSync")["failed"],1)
        self.assertEqual(summarize(snapshots[-1],"FoneSync")["completed"],0)

    def test_reporting_failure_and_interruption(self):
        def fail(_):
            raise OSError("disk full")
        p=Progress([("NAS","nas",None)],fail)
        p.stage("nas","scanning")
        p.finish(interrupted=True)
        self.assertEqual(p.data["status"],"incomplete")
        self.assertEqual(p.data["targets"]["nas"]["status"],"interrupted")

if __name__=="__main__":
    unittest.main(verbosity=2)
