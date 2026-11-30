"""Desktop gallery for the already-synchronized local library."""
from concurrent.futures import ThreadPoolExecutor
from collections import OrderedDict
from datetime import datetime
import json
import os
import subprocess
import tkinter as tk
from tkinter import ttk, messagebox
from PIL import Image, ImageOps, ImageTk
from .gallery_model import scan_library, select_media, albums, date_group, is_link


def thumbnail(item, size):
    if item.video:
        return None
    try:
        if is_link(item.path):
            return None
        with Image.open(item.path) as source:
            source.draft("RGB", size)
            image = ImageOps.exif_transpose(source)
            image.thumbnail(size, Image.Resampling.LANCZOS)
            return image.convert("RGB")
    except (OSError, ValueError, Image.DecompressionBombError):
        return None


class Gallery:
    PAGE = 120

    def __init__(self, parent, cli):
        self.frame, self.cli = parent, cli
        self.items, self.visible = [], []
        self.source, self.fav_file, self.album = "", "", ""
        self.favourites = set()
        self.section = "Pictures"
        self.page = 0
        self.active = False
        self.closed = False
        self.scan = None
        self.scanner = ThreadPoolExecutor(max_workers=1)
        self.decoder = ThreadPoolExecutor(max_workers=2)
        self.cache = OrderedDict()
        self.pending = {}
        self.generation = 0
        self.resize_timer = None
        self.query = tk.StringVar()
        self.sort = tk.StringVar(value="Newest first")
        self.group = tk.StringVar(value="Day")
        self.tile = tk.DoubleVar(value=145)
        self.title = tk.StringVar(value="Pictures")
        self.info = tk.StringVar(value="Open settings to connect your library.")
        parent.columnconfigure(1, weight=1)
        parent.rowconfigure(1, weight=1)
        nav = ttk.Frame(parent, padding=(0, 6, 12, 0))
        nav.grid(row=0, column=0, rowspan=4, sticky="ns")
        ttk.Label(nav, text="Library", font=("Segoe UI", 15, "bold")).pack(anchor="w", pady=(0, 10))
        self.nav = {}
        for section in ("Pictures", "Videos", "Favourites", "Recently added", "Albums"):
            b = ttk.Button(nav, text=section, command=lambda s=section: self.navigate(s))
            b.pack(fill="x", pady=3, ipady=5)
            self.nav[section] = b
        ttk.Separator(nav).pack(fill="x", pady=10)
        ttk.Button(nav, text="Refresh library", command=self.refresh).pack(fill="x")
        ttk.Label(nav, text="All synced devices\nOne shared library", justify="left").pack(anchor="w", pady=12)
        top = ttk.Frame(parent)
        top.grid(row=0, column=1, sticky="ew")
        ttk.Label(top, textvariable=self.title, font=("Segoe UI", 17, "bold")).pack(side="left")
        ttk.Entry(top, textvariable=self.query, width=23).pack(side="right")
        ttk.Label(top, text="Search:").pack(side="right", padx=6)
        self.query.trace_add("write", lambda *_: self.schedule(reset=True))
        pane = ttk.Frame(parent)
        pane.grid(row=1, column=1, sticky="nsew", pady=8)
        self.canvas = tk.Canvas(pane, bg="#171b22", highlightthickness=0, takefocus=True)
        bar = ttk.Scrollbar(pane, command=self.scroll)
        self.canvas.configure(yscrollcommand=bar.set)
        bar.pack(side="right", fill="y")
        self.canvas.pack(fill="both", expand=True)
        self.canvas.bind("<Configure>", lambda _: self.schedule())
        self.canvas.bind("<MouseWheel>", self.wheel)
        self.canvas.bind("<Button-1>", self.click)
        self.canvas.bind("<Prior>", lambda _: self.change_page(-1))
        self.canvas.bind("<Next>", lambda _: self.change_page(1))
        controls = ttk.Frame(parent)
        controls.grid(row=2, column=1, sticky="ew")
        for v, opts in ((self.sort, ("Newest first", "Oldest first", "Date added – newest first", "Date added – oldest first", "Name A-Z", "Largest files")),
                        (self.group, ("Day", "Month", "Year", "None"))):
            box = ttk.Combobox(controls, state="readonly", textvariable=v, values=opts, width=13)
            box.pack(side="left", padx=(0, 5))
            box.bind("<<ComboboxSelected>>", lambda _: self.render(reset=True))
        ttk.Label(controls, text="Size").pack(side="left", padx=3)
        ttk.Scale(controls, from_=90, to=240, variable=self.tile, command=lambda _: self.schedule()).pack(side="left", fill="x", expand=True)
        self.back = ttk.Button(controls, text="‹", width=3, command=lambda: self.change_page(-1))
        self.back.pack(side="left", padx=3)
        self.forward = ttk.Button(controls, text="›", width=3, command=lambda: self.change_page(1))
        self.forward.pack(side="left", padx=3)
        self.page_label = ttk.Label(controls)
        self.page_label.pack(side="left")
        ttk.Label(parent, textvariable=self.info, wraplength=750).grid(row=3, column=1, sticky="ew", pady=5)
        parent.bind("<Destroy>", self.destroy, add="+")
        self.hits = []
        self.refs = []
        self.navigate("Pictures")
        self.poll()
        self.auto_refresh()

    def destroy(self, event):
        if event.widget is self.frame:
            self.closed = True
            self.scanner.shutdown(wait=False, cancel_futures=True)
            self.decoder.shutdown(wait=False, cancel_futures=True)

    def set_active(self, active):
        self.active = active
        if active:
            self.refresh()

    def auto_refresh(self):
        if self.closed:
            return
        if self.active:
            self.refresh()
        self.frame.after(30000, self.auto_refresh)

    def refresh(self):
        if self.closed or self.scan is not None:
            return
        try:
            if not os.path.isfile(self.cli.CONFIG):
                self.info.set("Save your sync settings first.")
                return
            path = os.path.abspath(self.cli.load_config()["local_folder"])
            fav = os.path.join(self.cli.APP_DIR, "gallery-favourites.json")
            if path != self.source or fav != self.fav_file:
                self.source, self.fav_file = path, fav
                self.items, self.favourites = [], set()
                self.cache.clear()
                self.album = ""
                try:
                    with open(fav, encoding="utf-8") as f:
                        self.favourites = set(json.load(f))
                except (OSError, ValueError, TypeError):
                    pass
                self.render(reset=True)
            self.info.set("Refreshing synchronized files...")
            self.scan = self.scanner.submit(scan_library, path, os.path.join(self.cli.APP_DIR, 'gallery-dates.db'))
        except Exception as e:
            self.info.set(str(e))

    def poll(self):
        if self.closed:
            return
        if self.scan and self.scan.done():
            f, self.scan = self.scan, None
            try:
                items = f.result()
                if set(items) != set(self.items):
                    self.items = items
                    self.render()
                else:
                    self.update_info()
            except Exception as e:
                self.items = []
                self.render()
                self.info.set("Gallery unavailable: " + str(e))
        changed = False
        for key, f in list(self.pending.items()):
            if f.done():
                del self.pending[key]
                try:
                    im = f.result()
                    self.cache[key] = ImageTk.PhotoImage(im, master=self.canvas) if im else None
                except Exception:
                    self.cache[key] = None
                changed = True
        while len(self.cache) > 360:
            self.cache.popitem(last=False)
        if changed:
            self.draw()
        self.frame.after(100, self.poll)

    def navigate(self, section):
        self.section, self.album = section, ""
        for name, b in self.nav.items():
            b.state(["disabled"] if name == section and name != "Albums" else ["!disabled"])
        self.render(reset=True)

    def schedule(self, reset=False):
        if self.resize_timer:
            self.frame.after_cancel(self.resize_timer)
        self.resize_timer = self.frame.after(130, lambda: self.render(reset))

    def update_info(self):
        self.info.set(f"{len(self.visible):,} of {len(self.items):,} media items · Local synced files · Capture dates · recently added on this device")

    def render(self, reset=False):
        if self.resize_timer:
            self.frame.after_cancel(self.resize_timer)
        self.resize_timer = None
        if self.closed:
            return
        self.title.set(self.album or self.section)
        section = "Pictures" if self.section == "Albums" else self.section
        self.visible = select_media(self.items, section, self.query.get(), self.album, self.favourites, self.sort.get())
        if self.section == "Albums" and not self.album:
            self.cards = [(g[0], name, len(g)) for name, g in albums(self.visible)]
        else:
            self.cards = [(item, i, None) for i, item in enumerate(self.visible)]
        self.pages = max(1, (len(self.cards) + self.PAGE - 1) // self.PAGE)
        self.page = 0 if reset else min(self.page, self.pages - 1)
        self.page_label.configure(text=f"{self.page + 1}/{self.pages}")
        self.back.state(["!disabled"] if self.page else ["disabled"])
        self.forward.state(["!disabled"] if self.page + 1 < self.pages else ["disabled"])
        self.update_info()
        if reset:
            self.canvas.yview_moveto(0)
        self.draw()

    def change_page(self, step):
        self.page = max(0, min(self.pages - 1, self.page + step))
        self.canvas.yview_moveto(0)
        self.render()

    def draw(self):
        c = self.canvas
        c.delete("all")
        self.hits, self.refs = [], []
        width = max(c.winfo_width(), 110)
        side = int(self.tile.get())
        cols = max(1, (width - 8) // (side + 9))
        cell = max(1, (width - 8) // cols)
        side = max(70, min(side, cell - 8))
        y, col, last = 4, 0, None
        grouped = self.section != "Albums" or bool(self.album)
        by_added = self.section == "Recently added" or self.sort.get().startswith("Date added")
        group = self.group.get() if grouped and (by_added or self.sort.get() in ("Newest first", "Oldest first")) else "None"
        current = self.cards[self.page*self.PAGE:(self.page+1)*self.PAGE]
        for item, target, count in current:
            label = date_group(item, group, by_added)
            if label and label != last:
                if col:
                    y += side + 45
                    col = 0
                c.create_text(10, y+12, anchor="w", fill="#e5eaf2", text=label, font=("Segoe UI", 11, "bold"))
                y += 29
                last = label
            x = 6 + col*cell
            c.create_rectangle(x, y, x+side, y+side, fill="#29313d", outline="#394656")
            key = (item.path, item.stamp, item.size, side)
            if key in self.cache:
                img = self.cache[key]
                self.cache.move_to_end(key)
                if img:
                    c.create_image(x+side/2, y+side/2, image=img)
                    self.refs.append(img)
            else:
                img = None
                if key not in self.pending and len(self.pending) < 40:
                    self.pending[key] = self.decoder.submit(thumbnail, item, (side-2, side-2))
            if not img:
                c.create_text(x+side/2, y+side/2, fill="#b9c9da", text="▶ VIDEO" if item.video else item.name.rpartition(".")[2].upper())
            if item.relative in self.favourites:
                c.create_text(x+side-5, y+5, fill="#ffcf66", text="★", anchor="ne")
            name = target.rsplit("/", 1)[-1] if count is not None else item.name
            limit = max(10, side//8)
            if len(name) > limit:
                name = name[:limit-1] + "…"
            c.create_text(x+2, y+side+5, fill="#e9edf4", text=name, anchor="nw")
            if count is not None:
                c.create_text(x+2, y+side+23, fill="#aab8ca", text=f"{count:,} items", anchor="nw")
            self.hits.append((x, y, x+side, y+side+43, target))
            col += 1
            if col == cols:
                y += side+45
                col = 0
        if col:
            y += side+45
        if not current:
            c.create_text(15, 15, anchor="nw", fill="#c3cad6", text="No matching synchronized photos or videos.")
        c.configure(scrollregion=(0,0,width,max(y+8,c.winfo_height())))

    def scroll(self, *args):
        self.canvas.yview(*args)

    def wheel(self, event):
        self.scroll("scroll", -3 if event.delta > 0 else 3, "units")
        return "break"

    def click(self, event):
        self.canvas.focus_set()
        x, y = event.x, self.canvas.canvasy(event.y)
        for l,t,r,b,target in self.hits:
            if l <= x <= r and t <= y <= b:
                if isinstance(target, str):
                    self.album = target
                    self.render(reset=True)
                else:
                    self.viewer(list(self.visible), target)
                return

    def favourite(self, item):
        new = set(self.favourites)
        if item.relative in new:
            new.remove(item.relative)
        else:
            new.add(item.relative)
        self.cli.atomic_json(self.fav_file, sorted(new))
        self.favourites = new
        self.render()

    def viewer(self, items, index):
        w = tk.Toplevel(self.frame)
        w.geometry("1000x720")
        w.title("PhotoSync · Viewer")
        title = tk.StringVar()
        fav = tk.StringVar()
        top = ttk.Frame(w, padding=8)
        top.pack(fill="x")
        ttk.Label(top, textvariable=title).pack(side="left", fill="x", expand=True)
        image = tk.Label(w, bg="#101318", fg="white")
        image.pack(fill="both", expand=True)
        bottom = ttk.Frame(w, padding=8)
        bottom.pack(fill="x")
        executor = ThreadPoolExecutor(max_workers=1)
        future = None
        current = index
        closed = False
        timer = None
        slide_timer = None
        playing = False
        def item():
            return items[current]
        def show():
            nonlocal future
            if closed:
                return
            i = item()
            title.set(f"{current+1}/{len(items)} · {i.name}")
            fav.set("★ Favourite" if i.relative in self.favourites else "☆ Favourite")
            image.configure(image="", text="Open in Windows media player" if i.video else "Loading photo...")
            image.image = None
            if future:
                future.cancel()
            future = executor.submit(thumbnail, i, (max(100,image.winfo_width()),max(100,image.winfo_height())))
        def poll():
            nonlocal future
            if closed:
                return
            if future and future.done():
                try:
                    im = future.result()
                    if im:
                        photo = ImageTk.PhotoImage(im, master=w)
                        image.configure(image=photo, text="")
                        image.image = photo
                    elif not item().video:
                        image.configure(text="Preview unavailable. Open with Windows.")
                except Exception:
                    image.configure(text="Preview unavailable.")
                future = None
            w.after(80,poll)
        def move(step):
            nonlocal current
            current = (current + step) % len(items)
            show()
        def open_file():
            try:
                if is_link(item().path):
                    raise OSError("File is a link")
                os.startfile(item().path)
            except OSError as e:
                messagebox.showerror("PhotoSync", str(e), parent=w)
        def open_folder():
            try:
                subprocess.Popen(["explorer.exe", "/select,", item().path])
            except OSError as e:
                messagebox.showerror("PhotoSync", str(e), parent=w)
        def details():
            i=item()
            messagebox.showinfo("Details", f"{i.relative}\n{datetime.fromtimestamp(i.taken):%Y-%m-%d %H:%M}\n{i.size:,} bytes", parent=w)
        def star():
            try:
                self.favourite(item())
                fav.set("★ Favourite" if item().relative in self.favourites else "☆ Favourite")
            except OSError as e:
                messagebox.showerror("PhotoSync",str(e),parent=w)
        def slide():
            nonlocal slide_timer
            slide_timer = None
            if playing and not closed:
                move(1)
                slide_timer = w.after(3000,slide)
        def toggle():
            nonlocal playing, slide_timer
            playing = not playing
            play_button.configure(text="Stop slideshow" if playing else "Slideshow")
            if playing:
                slide_timer = w.after(3000,slide)
            elif slide_timer:
                w.after_cancel(slide_timer)
                slide_timer = None
        def full():
            w.attributes("-fullscreen",not bool(w.attributes("-fullscreen")))
        def resize(_):
            nonlocal timer
            if timer:
                w.after_cancel(timer)
            timer=w.after(180,show)
        def close():
            if not closed:
                w.destroy()
        def cleanup(event):
            nonlocal closed
            if event.widget is w:
                closed=True
                executor.shutdown(wait=False,cancel_futures=True)
        w.bind("<Destroy>",cleanup,add="+")
        for text, command in (("‹ Previous",lambda:move(-1)),("Next ›",lambda:move(1)),("Open file",open_file),("Folder",open_folder),("Details",details)):
            ttk.Button(bottom,text=text,command=command).pack(side="left",padx=3)
        ttk.Button(bottom,textvariable=fav,command=star).pack(side="left",padx=3)
        play_button=ttk.Button(bottom,text="Slideshow",command=toggle)
        play_button.pack(side="left",padx=3)
        ttk.Button(bottom,text="Full screen",command=full).pack(side="right")
        w.bind("<Left>",lambda _:move(-1))
        w.bind("<Right>",lambda _:move(1))
        w.bind("<F11>",lambda _:full())
        w.bind("<Escape>",lambda _:close())
        w.protocol("WM_DELETE_WINDOW",close)
        image.bind("<Configure>",resize)
        w.after(150,show)
        poll()
