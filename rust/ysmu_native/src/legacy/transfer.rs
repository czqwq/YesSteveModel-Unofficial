//! Bulk host views and sync resource export. Upstream projector.cc:1216-1224 serializes
//! native-owned payloads before crossing JNI. The port keeps its existing sync wire format.
use super::value::Value as V;

pub fn packed(value: &V) -> Vec<u8> {
    fn write(out: &mut Vec<u8>, v: &V) {
        match v {
            V::Null => out.push(0),
            V::Bool(v) => {
                out.push(1);
                out.push(*v as u8);
            }
            V::Int(v) => {
                out.push(2);
                out.extend(v.to_be_bytes());
            }
            V::Float(v) => {
                out.push(3);
                out.extend(v.to_be_bytes());
            }
            V::String(v) => {
                out.push(4);
                bytes(out, v.as_bytes());
            }
            V::Bytes(v) => {
                out.push(5);
                bytes(out, v);
            }
            V::Floats(v) => {
                out.push(6);
                size(out, v.len());
                for f in v {
                    out.extend(f.to_be_bytes());
                }
            }
            V::List(v) => {
                out.push(7);
                size(out, v.len());
                for e in v {
                    write(out, e);
                }
            }
            V::Object(v) => {
                out.push(8);
                size(out, v.len());
                for (k, e) in v {
                    bytes(out, k.as_bytes());
                    write(out, e);
                }
            }
        }
    }
    fn size(out: &mut Vec<u8>, len: usize) {
        out.extend((len as u32).to_be_bytes());
    }
    fn bytes(out: &mut Vec<u8>, v: &[u8]) {
        size(out, v.len());
        out.extend(v);
    }
    let mut out = Vec::new();
    write(&mut out, value);
    out
}

struct Writer(Vec<u8>);
impl Writer {
    fn var(&mut self, mut n: u32) {
        while n & !127 != 0 {
            self.0.push((n as u8 & 127) | 128);
            n >>= 7;
        }
        self.0.push(n as u8);
    }
    fn int(&mut self, v: &V) {
        self.var(v.number() as i32 as u32);
    }
    fn size(&mut self, n: usize) {
        self.var(n as u32);
    }
    fn text(&mut self, v: &V) {
        let s = v.text().as_bytes();
        self.size(s.len());
        self.0.extend(s);
    }
    fn float(&mut self, v: f32) {
        // YSMByteBuf.java:12 orders the existing sync stream LITTLE_ENDIAN.
        // The packed host view above is a separate, big-endian transfer.
        self.0.extend(v.to_le_bytes());
    }
    fn number(&mut self, v: &V) {
        self.float(v.number() as f32);
    }
    fn vector(&mut self, v: &V) {
        for i in 0..3 {
            self.float(*v.floats().get(i).unwrap_or(&0.0));
        }
    }
    fn molang(&mut self, v: &V) -> Result<(), String> {
        match v {
            V::Float(f) => {
                self.0.push(1);
                self.float(*f);
            }
            V::String(_) => {
                self.0.push(2);
                self.text(v);
            }
            _ => return Err("invalid native Molang value".into()),
        }
        Ok(())
    }
    fn optional(&mut self, v: &V) {
        let present = !v.text().is_empty();
        self.var(present as u32);
        if present {
            self.text(v);
        }
    }
    fn channel(&mut self, v: &V) -> Result<(), String> {
        self.size(v.items().len());
        for frame in v.items() {
            self.float(frame.get("timestamp").number() as f32 * 20.0);
            self.int(frame.get("interpolationMode"));
            let pre = frame.get("hasPreData").boolean();
            for n in frame.get(if pre { "preData" } else { "postData" }).items() {
                self.molang(n)?;
            }
            self.var(pre as u32);
            if pre {
                for n in frame.get("postData").items() {
                    self.molang(n)?;
                }
            }
        }
        Ok(())
    }
}

pub fn geometry(v: &V) -> Vec<u8> {
    let mut w = Writer(Vec::new());
    w.size(v.get("bones").items().len());
    for bone in v.get("bones").items() {
        w.text(bone.get("parentName"));
        w.size(bone.get("cubes").items().len());
        for cube in bone.get("cubes").items() {
            w.size(cube.get("faces").items().len());
            for face in cube.get("faces").items() {
                w.vector(face.get("normal"));
                for i in 0..4 {
                    w.vector(&face.get("positions").items()[i]);
                    w.float(face.get("u").floats()[i]);
                    w.float(face.get("v").floats()[i]);
                }
            }
            for key in ["unkInt1", "unkInt2", "unkInt3"] {
                w.int(cube.get(key));
            }
        }
        w.text(bone.get("name"));
        for key in ["unkPad1", "unkPad2", "unkPad3", "unkPad4", "unkPad5"] {
            w.int(bone.get(key));
        }
        w.vector(bone.get("pivot"));
        w.vector(bone.get("rotation"));
    }
    w.text(v.get("identifier"));
    for key in [
        "textureHeight",
        "textureWidth",
        "visibleBoundsHeight",
        "visibleBoundsWidth",
    ] {
        w.number(v.get(key));
    }
    let offset = v.get("visibleBoundsOffset").floats();
    w.size(offset.len());
    for f in offset {
        w.float(*f);
    }
    w.number(v.get("unkFloat1"));
    w.number(v.get("unkFloat2"));
    w.var(0);
    for key in ["footerPad1", "footerPad2", "footerPad3"] {
        w.int(v.get(key));
    }
    w.0
}

pub fn animations(v: &V) -> Result<Vec<u8>, String> {
    let mut w = Writer(Vec::new());
    w.size(v.get("animations").entries().len());
    for (_, a) in v.get("animations").entries() {
        w.text(a.get("name"));
        w.float(a.get("length").number() as f32 * 20.0);
        w.int(a.get("loopMode"));
        w.int(a.get("unkInt1"));
        w.int(a.get("unkInt2"));
        let blend = a.get("blendWeight");
        w.var((!blend.is_null()) as u32);
        if !blend.is_null() {
            w.molang(blend)?;
        }
        w.int(a.get("unkInt4"));
        w.size(a.get("boneAnimations").items().len());
        for bone in a.get("boneAnimations").items() {
            w.text(bone.get("boneName"));
            for key in ["rotation", "position", "scale"] {
                w.channel(bone.get(key))?;
            }
        }
        w.size(a.get("timelineEvents").items().len());
        for event in a.get("timelineEvents").items() {
            w.size(event.get("events").items().len());
            for s in event.get("events").items() {
                w.text(s);
            }
            w.float(event.get("timestamp").number() as f32 * 20.0);
        }
        w.size(a.get("soundEffects").items().len());
        for sound in a.get("soundEffects").items() {
            w.text(sound.get("effectName"));
            w.float(sound.get("timestamp").number() as f32 * 20.0);
        }
        w.optional(a.get("animSpeed"));
        w.optional(a.get("animTimeUpdate"));
    }
    Ok(w.0)
}
