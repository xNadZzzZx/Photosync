"""Read local image metadata without modifying or uploading the photograph."""
from datetime import datetime
import math
import os
from fractions import Fraction
from .photo_actions import checked_media
from .gallery_model import is_link
from .file_browser_model import size_label


def text(value):
    if isinstance(value, bytes):
        value = value.decode("utf-8", errors="replace")
    return " ".join(value.replace("\x00","").split())[:500] if isinstance(value,str) else ""


def number(value):
    try:
        n = float(value)
        return n if math.isfinite(n) else None
    except (TypeError, ValueError, OverflowError, ZeroDivisionError):
        return None


def coordinate(value, direction, limit):
    if not isinstance(value, (tuple,list)) or len(value)!=3:
        return None
    p=[number(x) for x in value]
    if any(x is None or x<0 for x in p) or p[1]>=60 or p[2]>=60:
        return None
    direction=text(direction).upper()
    if direction not in (("N","S") if limit==90 else ("E","W")):
        return None
    coord=p[0]+p[1]/60+p[2]/3600
    return (-coord if direction in ("S","W") else coord) if coord<=limit else None


def timestamp(value):
    try:
        return datetime.fromtimestamp(value).strftime("%Y-%m-%d %H:%M:%S")
    except (ValueError, OverflowError, OSError):
        return "Unavailable"


def read_details(root,item):
    if not root or not os.path.isdir(root) or is_link(root):
        raise OSError("The photo library is unavailable.")
    path=checked_media(root,item)
    sections={"File information":[("Filename",item.name),("Album",item.album),
              ("Path",path),("Size",f"{size_label(item.size)} ({item.size:,} bytes)"),
              ("Modified",timestamp(item.modified)),("Added to library",timestamp(item.date_added))]}
    if item.imported_ns:
        sections["File information"].append(("Imported on this PC",timestamp(item.imported_ns/1e9)))
    if item.video:
        sections["Video"]=[("Format",item.name.rpartition(".")[2].upper()),
                            ("Technical metadata","Not available in this details view")]
        return sections
    from PIL import Image
    image_rows=[]
    camera=[]
    location=[]
    capture=""
    try:
        with Image.open(path) as im:
            w,h=im.size
            image_rows.extend([("Format",im.format or item.name.rpartition(".")[2].upper()),
                               ("Resolution",f"{w:,} × {h:,} pixels"),
                               ("Megapixels",f"{w*h/1_000_000:.1f} MP"),("Color mode",im.mode)])
            try:
                exif=im.getexif()
            except Exception:
                exif={}
            def ifd(key):
                try:
                    return exif.get_ifd(key)
                except Exception:
                    return {}
            nested,gps=ifd(34665),ifd(34853)
            def tag(key):
                return nested.get(key,exif.get(key))
            raw=text(tag(36867) or tag(36868))
            if raw:
                try:
                    capture=datetime.strptime(raw,"%Y:%m:%d %H:%M:%S").strftime("%Y-%m-%d %H:%M:%S")
                    offset=text(tag(36881) or tag(36882))
                    if offset:
                        capture+=" "+offset
                except ValueError:
                    pass
            for key,label in ((271,"Camera make"),(272,"Camera model"),(42036,"Lens"),(305,"Software")):
                val=text(tag(key))
                if val:
                    camera.append((label,val))
            aperture=number(tag(33437))
            if aperture and aperture>0:
                camera.append(("Aperture",f"f/{aperture:g}"))
            exposure=number(tag(33434))
            if exposure and exposure>0:
                display=str(Fraction(exposure).limit_denominator(100000)) if exposure<1 else f"{exposure:g}"
                camera.append(("Exposure",display+" s"))
            for key,label,suffix in ((34855,"ISO",""),(37386,"Focal length"," mm"),(41989,"35 mm equivalent"," mm")):
                n=number(tag(key))
                if n and n>0:
                    camera.append((label,f"{n:g}"+suffix))
            orientation=number(tag(274))
            if orientation in (1,2,3,4,5,6,7,8):
                image_rows.append(("Orientation",{
                    1:"Normal",2:"Mirrored",3:"Rotated 180°",4:"Mirrored vertically",
                    5:"Transposed",6:"Rotated 90° clockwise",7:"Transverse",
                    8:"Rotated 90° counterclockwise"}[int(orientation)]))
            lat=coordinate(gps.get(2),gps.get(1),90)
            lon=coordinate(gps.get(4),gps.get(3),180)
            if lat is not None and lon is not None:
                location.append(("GPS coordinates",f"{lat:.6f}, {lon:.6f}"))
    except (OSError,ValueError,Image.DecompressionBombError):
        image_rows=[("Format",item.name.rpartition(".")[2].upper()),("Image metadata","Unsupported or unreadable image format")]
    checked_media(root,item)
    image_rows.append(("Date taken (EXIF)",capture or "Not recorded"))
    if not capture:
        image_rows.append(("Gallery date (estimated)",timestamp(item.taken)))
    sections["Image"]=image_rows
    sections["Camera"]=camera or [("Camera data","Not recorded")]
    sections["Location"]=location or [("GPS","Not recorded")]
    return sections


def details_text(sections):
    return "\n\n".join(name+"\n"+"\n".join(f"{key}: {value}" for key,value in fields)
                       for name,fields in sections.items())
