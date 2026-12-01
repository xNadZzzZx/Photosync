"""Export readable activity logs, not application settings or credentials."""
import os
import tempfile
from datetime import datetime


def export_activity_text(app_dir, destination, preview=""):
    app_dir=os.path.realpath(app_dir)
    destination=os.path.realpath(destination)
    try:
        inside=os.path.normcase(os.path.commonpath((app_dir,destination)))==os.path.normcase(app_dir)
    except ValueError:
        inside=False  # Windows drive letters differ
    if inside:
        raise ValueError("Save the export outside PhotoSync's application-data folder.")
    directory=os.path.dirname(destination)
    fd,tmp=tempfile.mkstemp(prefix=".photosync-log-",suffix=".tmp",dir=directory)
    try:
        with os.fdopen(fd,"w",encoding="utf-8",newline="\n") as out:
            out.write("PhotoSync activity export\n"+datetime.now().astimezone().isoformat()+"\n")
            out.write("May contain private filenames and paths. Review before sharing.\n")
            for suffix in (".3",".2",".1",""):
                filename="photosync.log"+suffix
                path=os.path.join(app_dir,filename)
                try:
                    with open(path,"r",encoding="utf-8",errors="replace") as log:
                        out.write("\n=== "+filename+" ===\n")
                        while True:
                            chunk=log.read(65536)
                            if not chunk:
                                break
                            out.write(chunk)
                except FileNotFoundError:
                    continue
            if preview:
                out.write("\n=== Current preview ===\n"+preview+"\n")
        os.replace(tmp,destination)
    finally:
        if os.path.exists(tmp):
            os.unlink(tmp)
