#!/usr/bin/env python3
"""Export launcher artwork from Android XML only. Offline developer tool, not an app dependency.
Install CairoSVG and Pillow on the build workstation, then run this file.
Generated legacy and Play assets stay outside app/src/main/res (minSdk 29).
"""
from pathlib import Path
from io import BytesIO
import xml.etree.ElementTree as ET
import cairosvg
from PIL import Image, ImageDraw

ROOT = Path(__file__).resolve().parents[1]
RES = ROOT / 'app/src/main/res/drawable'
OUT = ROOT / 'icon-assets'
A = '{http://schemas.android.com/apk/res/android}'
AP = '{http://schemas.android.com/aapt}'
S = 'http://www.w3.org/2000/svg'
ET.register_namespace('', S)

def get(e, k, default=None):
    return e.get(A+k, default)

def color(c):
    if len(c)==9: return '#'+c[3:], int(c[1:3],16)/255
    return c, 1

def svg(layers, viewbox='0 0 108 108'):
    doc = ET.Element('{'+S+'}svg', {'viewBox':viewbox,'width':'108','height':'108'})
    defs=ET.SubElement(doc,'{'+S+'}defs')
    def add(parent, e):
        if e.tag=='group':
            t=f'translate({get(e,"translateX",0)} {get(e,"translateY",0)}) rotate({get(e,"rotation",0)}) scale({get(e,"scaleX",1)} {get(e,"scaleY",1)})'
            node=ET.SubElement(parent,'{'+S+'}g',{'transform':t})
            for child in e: add(node,child)
        elif e.tag=='path':
            d={'d':get(e,'pathData'),'fill':'none','fill-rule':'evenodd' if get(e,'fillType')=='evenOdd' else 'nonzero'}
            for key,target in [('fillColor','fill'),('strokeColor','stroke')]:
                c=get(e,key)
                if c:
                    d[target],alpha=color(c);d[target+'-opacity']=str(alpha*float(get(e,target+'Alpha',1)))
            if get(e,'strokeWidth'):
                d.update({'stroke-width':get(e,'strokeWidth'),'stroke-linecap':get(e,'strokeLineCap','butt'),'stroke-linejoin':get(e,'strokeLineJoin','miter')})
            for at in e.findall(AP+'attr'):
                g=at.find('gradient'); assert g is not None and get(g,'type')=='linear'
                gid='gradient'+str(len(defs)); grad=ET.SubElement(defs,'{'+S+'}linearGradient',{'id':gid,'gradientUnits':'userSpaceOnUse',**{a:get(g,b) for a,b in [('x1','startX'),('y1','startY'),('x2','endX'),('y2','endY')]}})
                for stop in g.findall('item'):
                    c,alpha=color(get(stop,'color'));ET.SubElement(grad,'{'+S+'}stop',{'offset':get(stop,'offset'),'stop-color':c,'stop-opacity':str(alpha)})
                d['fill']='url(#'+gid+')';d['fill-opacity']=get(e,'fillAlpha','1')
            ET.SubElement(parent,'{'+S+'}path',d)
        else: raise ValueError(e.tag)
    for layer in layers:
        for e in ET.parse(RES/f'ic_launcher_{layer}.xml').getroot():add(doc,e)
    return ET.tostring(doc,encoding='utf-8',xml_declaration=True)

def render(source, size):
    return Image.open(BytesIO(cairosvg.svg2png(bytestring=source,output_width=size,output_height=size))).convert('RGBA')

def main():
    OUT.mkdir(exist_ok=True)
    # The 72dp launcher viewport excludes the 18dp parallax margin on each edge.
    source=svg(['background','foreground'],'18 18 72 72')
    master=render(source,1024)
    master.resize((512,512),Image.Resampling.LANCZOS).save(OUT/'play-store-512.png',optimize=True)
    for density,size in [('mdpi',48),('hdpi',72),('xhdpi',96),('xxhdpi',144),('xxxhdpi',192)]:
        folder=OUT/'legacy-res'/f'mipmap-{density}';folder.mkdir(parents=True,exist_ok=True)
        master.resize((size,size),Image.Resampling.LANCZOS).save(folder/'ic_launcher.png',optimize=True)
        alpha=Image.new('L',master.size);ImageDraw.Draw(alpha).ellipse((0,0,1023,1023),fill=255)
        rounded=master.copy();rounded.putalpha(alpha)
        rounded.resize((size,size),Image.Resampling.LANCZOS).save(folder/'ic_launcher_round.png',optimize=True)
    (OUT/'launcher-preview.svg').write_bytes(source)
    (OUT/'monochrome-preview.svg').write_bytes(svg(['monochrome'],'18 18 72 72'))

if __name__=='__main__':main()
