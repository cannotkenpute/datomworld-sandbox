FROM python:3.12-slim@sha256:df5f432ededef71dda688441d1e57f631b2427541ac6cce5cf65da41745d3f76
RUN apt-get update && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends libtk8.6 xvfb openbox fonts-dejavu-core python3-pil python3-xlib x11-xserver-utils && rm -rf /var/lib/apt/lists/*
RUN python -I -c 'import tkinter;print(tkinter.TkVersion)' && /usr/bin/python3 -I -c 'import PIL.Image, Xlib.ext.xtest'
