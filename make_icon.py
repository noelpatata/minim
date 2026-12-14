# Draws minim.ico (a round coral disc with a white eighth note) and makes the Desktop shortcut.
import os, subprocess
from PIL import Image, ImageDraw

HERE = os.path.dirname(os.path.abspath(__file__))
S = 256
im = Image.new("RGBA", (S, S), (0, 0, 0, 0))
d = ImageDraw.Draw(im)
d.ellipse((8, 8, S - 8, S - 8), fill=(232, 88, 79, 255))
# note head + stem + flag
d.ellipse((70, 150, 132, 196), fill="white")
d.rectangle((118, 60, 132, 175), fill="white")
d.polygon([(132, 60), (190, 92), (190, 122), (132, 92)], fill="white")
ico = os.path.join(HERE, "minim.ico")
im.save(ico, sizes=[(16, 16), (24, 24), (32, 32), (48, 48), (64, 64), (128, 128), (256, 256)])

desk = os.path.join(os.environ["USERPROFILE"], "Desktop", "Minim.lnk")
pyw = os.path.join(HERE, "venv", "Scripts", "pythonw.exe")
ps = (f"$s=(New-Object -ComObject WScript.Shell).CreateShortcut('{desk}');"
      f"$s.TargetPath='{pyw}';$s.Arguments='\"{os.path.join(HERE, 'minim.pyw')}\"';"
      f"$s.WorkingDirectory='{HERE}';$s.IconLocation='{ico}';$s.Description='Minim music player';$s.Save()")
subprocess.run(["powershell", "-NoProfile", "-Command", ps], check=True, creationflags=0x08000000)
print("ok", ico, desk)
