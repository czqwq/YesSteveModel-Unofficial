//! Layout: upstream modules/legacy/src/v3/container/decoder.cc:390-1743.
use super::reader::Reader;
use super::value::{object, Result, Value as V};
use std::collections::HashSet;
pub struct Decoder<'a> {
    r: Reader<'a>,
    version: u32,
    sync: bool,
}
fn entity() -> V {
    object([
        ("animationFiles", V::object()),
        ("textures", V::object()),
        ("animationControllerFiles", V::list()),
    ])
}
pub fn animation_key(kind: u32) -> Result<&'static str> {
    match kind {
        1 => Ok("main"),
        2 => Ok("arm"),
        3 => Ok("extra"),
        4 => Ok("tac"),
        5 => Ok("arrow"),
        6 => Ok("carryon"),
        7 => Ok("parcool"),
        8 => Ok("swem"),
        9 => Ok("slashblade"),
        10 => Ok("tlm"),
        11 => Ok("fp_arm"),
        12 => Ok("immersive_melodies"),
        13 => Ok("irons_spell_books"),
        _ => Err(format!("invalid animation type {kind}")),
    }
}
impl<'a> Decoder<'a> {
    fn modern(&mut self, model: &mut V) -> Result<()> {
        model.set("soundFiles", self.sounds(true)?);
        let mut functions = V::object();
        for _ in 0..self.r.size()? {
            let name = self.r.string()?;
            let hash = self.r.string()?;
            let data = if self.sync {
                self.r.blob(66 * 1024 * 1024)?
            } else {
                V::Bytes(self.r.string()?.into_bytes().into())
            };
            functions.insert(name, object([("hash", hash.into()), ("data", data)]))?;
        }
        model.set("functionFiles", functions);
        let mut languages = V::object();
        for _ in 0..self.r.size()? {
            let name = self.r.string()?;
            let hash = self.r.string()?;
            languages.insert(
                name,
                object([("hash", hash.into()), ("data", self.r.string_map()?)]),
            )?;
        }
        model.set("languageFiles", languages);
        if self.version >= 27 {
            model.set("vehicles", self.replacements("Vehicle")?);
            model.set("projectiles", self.replacements("Projectile")?);
        } else {
            model.set("projectiles", self.replacements("Projectile")?);
            if self.version >= 21 {
                model.set("vehicles", self.replacements("Vehicle")?);
            }
        }
        let player = self.r.optional()?;
        if self.sync && !player {
            return Err("sync player marker is not 1".into());
        }
        if player {
            let mut main = entity();
            let mut files = V::object();
            for _ in 0..self.r.size()? {
                let kind = self.r.var()?;
                let hash = self.r.string()?;
                let mut file = self.animations()?;
                file.set("animType", kind as i32);
                file.set("fileHash", hash);
                if self.sync {
                    // YSMU sync is a separate wire contract: YSMBinaryDeserializer.java:200-208
                    // preserves unknown domains as unknown_<type>, including old folder caches' 0.
                    let key = animation_key(kind)
                        .map(str::to_owned)
                        .unwrap_or_else(|_| format!("unknown_{kind}"));
                    files.set(&key, file);
                } else {
                    // Historical decoder.cc:1618-1623 rejects domains with no target identity.
                    if !((1..=4).contains(&kind) || (6..=13).contains(&kind)) {
                        return Err(format!("invalid player animation type {kind}"));
                    }
                    files.insert(animation_key(kind)?, file)?;
                }
            }
            main.set("animationFiles", files);
            if self.sync {
                main.set("animationControllerFiles", self.controllers(true)?);
            } else {
                let mut files = V::list();
                let mut names = std::collections::HashSet::new();
                for _ in 0..self.r.size()? {
                    let name = self.r.string()?;
                    if !names.insert(name.clone()) {
                        return Err("duplicate controller file".into());
                    }
                    let hash = self.r.string()?;
                    let mut file = self.controller()?;
                    file.set("name", name);
                    file.set("hash", hash);
                    files.push(file);
                }
                main.set("animationControllerFiles", files);
            }
            let mut textures = V::object();
            for _ in 0..self.r.size()? {
                let name = self.r.string()?;
                let mut image = self.image(true, false, true)?;
                image.set("name", name.clone());
                self.pbr(&mut image, true, false)?;
                textures.insert(name, image)?;
            }
            main.set("textures", textures);
            for _ in 0..self.r.size()? {
                let kind = self.r.var()?;
                let hash = self.r.string()?;
                let mut geo = self.geometry()?;
                geo.set("modelType", kind as i32);
                geo.set("sha256", hash);
                let key = match kind {
                    1 => "mainModel",
                    2 => "armModel",
                    _ => return Err("invalid player geometry type".into()),
                };
                main.insert(key, geo)?;
            }
            model.set("mainEntity", main);
        }
        let mut props = model.take("properties");
        props.set("sha256", self.r.string()?);
        let meta = if self.r.optional()? {
            self.metadata()?
        } else {
            V::object()
        };
        model.set("metadata", meta);
        self.properties(&mut props)?;
        model.set("properties", props);
        self.avatars(model, false)?;
        let mut props = model.take("properties");
        if self.version >= 20 {
            let mut images = V::list();
            let mut names = std::collections::HashSet::new();
            for _ in 0..self.r.size()? {
                let name = self.r.string()?;
                if !names.insert(name.clone())
                    || !self.sync
                        && ![
                            "gui_foreground",
                            "gui_background",
                            "thumb-button",
                            "thumb-icon",
                        ]
                        .contains(&name.as_str())
                {
                    return Err("invalid GUI image role".into());
                }
                let mut image = self.image(false, false, false)?;
                image.set("name", name);
                images.push(image);
            }
            props.set("backgroundImages", images);
        }
        if self.version >= 27 {
            let origin = self.r.var()?;
            props.set("originIndex", origin as i32);
            let mut footer = model.take("footer");
            footer.set("version", origin as i32);
            model.set("footer", footer);
        }
        // YSMU's sync envelope extends historical numeric origin with the upstream semantic
        // version and stable identity. The marker leaves old sync payloads readable; historical
        // .ysm never consumes this host-only extension.
        if self.sync && self.r.starts_with(b"YMU2") {
            self.r.bytes(4)?;
            props.set("originVer", self.r.string()?);
            props.set("stableModelId", self.r.string()?);
            props.set("exactOriginVersion", true);
        }
        model.set("properties", props);
        Ok(())
    }
    fn legacy(&mut self, model: &mut V) -> Result<()> {
        for _ in 0..self.r.size()? {
            let feature = self.r.var()?;
            if !(1..=3).contains(&feature) {
                return Err("invalid feature".into());
            }
        }
        let mut geos = V::object();
        for _ in 0..self.r.size()? {
            let kind = self.r.var()?;
            if !(1..=3).contains(&kind) {
                return Err("invalid legacy geometry type".into());
            }
            let geo = if self.r.optional()? {
                self.geometry()?
            } else {
                V::Null
            };
            geos.insert(kind.to_string(), geo)?;
        }
        let mut animations = V::object();
        for _ in 0..self.r.size()? {
            let kind = self.r.var()?;
            if !(1..=11).contains(&kind) {
                return Err("invalid legacy animation type".into());
            }
            let file = if self.r.optional()? {
                self.animations()?
            } else {
                V::Null
            };
            animations.insert(kind.to_string(), file)?;
        }
        let mut main = model.take("mainEntity");
        if self.version >= 10 {
            let mut files = Vec::new();
            for _ in 0..self.r.size()? {
                files.push(if self.r.optional()? {
                    self.controller()?
                } else {
                    V::Null
                });
            }
            let names = self.r.string_map()?;
            if names.entries().len() != files.len() {
                return Err("controller names differ from values".into());
            }
            let mut list = V::list();
            for ((name, hash), mut file) in names.entries().iter().zip(files) {
                if file.is_null() {
                    continue;
                }
                file.set("name", name.clone());
                file.set("hash", hash.clone());
                list.push(file);
            }
            main.set("animationControllerFiles", list);
        }
        let mut textures = V::object();
        for _ in 0..self.r.size()? {
            let name = self.r.string()?;
            if self.version < 3 && !self.r.optional()? {
                return Err("null legacy texture".into());
            }
            let mut image = self.image(false, true, true)?;
            if self.version >= 3 {
                self.pbr(&mut image, false, true)?;
            }
            textures.insert(name, image)?;
        }
        if self.version >= 11 {
            let mut sounds = self.sounds(false)?;
            let hashes = self.r.string_map()?;
            if let V::Object(ref mut entries) = sounds {
                for (name, data) in entries {
                    if !hashes.get(name).is_null() {
                        data.set("hash", hashes.get(name).clone());
                    }
                }
            }
            model.set("soundFiles", sounds);
        }
        if self.version >= 16 {
            let data = self.r.string_map()?;
            let hashes = self.r.string_map()?;
            let mut functions = V::object();
            for (name, text) in data.entries() {
                let hash = hashes.get(name);
                functions.set(
                    name.clone(),
                    object([
                        (
                            "hash",
                            if hash.is_null() {
                                "".into()
                            } else {
                                hash.clone()
                            },
                        ),
                        ("data", V::Bytes(text.text().as_bytes().into())),
                    ]),
                );
            }
            model.set("functionFiles", functions);
        }
        if self.version >= 18 {
            let mut data = V::object();
            for _ in 0..self.r.size()? {
                let name = self.r.string()?;
                data.insert(name, self.r.string_map()?)?;
            }
            let hashes = self.r.string_map()?;
            let mut languages = V::object();
            for (name, entries) in data.entries() {
                let hash = hashes.get(name);
                languages.set(
                    name.clone(),
                    object([
                        (
                            "hash",
                            if hash.is_null() {
                                "".into()
                            } else {
                                hash.clone()
                            },
                        ),
                        ("data", entries.clone()),
                    ]),
                );
            }
            model.set("languageFiles", languages);
        }
        let mut avatars = V::object();
        if self.version >= 4 {
            for _ in 0..self.r.size()? {
                let name = self.r.string()?;
                let mut image = self.image(false, true, false)?;
                image.set("name", name.clone());
                avatars.insert(name, image)?;
            }
        }
        let mut geo_hashes = V::object();
        for _ in 0..self.r.size()? {
            let kind = self.r.var()?;
            if !(1..=3).contains(&kind) {
                return Err("invalid geometry hash type".into());
            }
            geo_hashes.insert(kind.to_string(), self.r.string()?)?;
        }
        let mut anim_hashes = V::object();
        for _ in 0..self.r.size()? {
            let kind = self.r.var()?;
            if !(1..=11).contains(&kind) {
                return Err("invalid animation hash type".into());
            }
            anim_hashes.insert(kind.to_string(), self.r.string()?)?;
        }
        let mut texture_hashes = V::object();
        for _ in 0..self.r.size()? {
            let name = self.r.string()?;
            let hash = self.r.string()?;
            let mut pbr = V::object();
            if self.version >= 3 {
                for _ in 0..self.r.size()? {
                    let role = self.r.var()?;
                    pbr.insert(role.to_string(), self.r.string()?)?;
                }
            }
            texture_hashes.insert(name, object([("hash", hash.into()), ("pbr", pbr)]))?;
        }
        let mut props = model.take("properties");
        props.set("sha256", self.r.string()?);
        let info = self.version >= 2 && self.r.optional()?;
        if info {
            let meta = if self.r.optional()? {
                self.metadata()?
            } else {
                V::object()
            };
            model.set("metadata", meta);
            self.properties(&mut props)?;
        }
        let mut arrow = entity();
        arrow.set("identifier", "minecraft:arrow");
        arrow.set("matchIds", V::List(vec!["arrow".into()]));
        let mut has_arrow = false;
        for (kind, mut geo) in match geos {
            V::Object(v) => v,
            _ => unreachable!(),
        } {
            let k = kind.parse::<u32>().unwrap();
            if geo.is_null() {
                has_arrow |= k == 3;
                continue;
            }
            geo.set("modelType", k as i32);
            if !geo_hashes.get(&kind).is_null() {
                geo.set("sha256", geo_hashes.get(&kind).clone());
            }
            match k {
                1 => main.set("mainModel", geo),
                2 => main.set("armModel", geo),
                3 => {
                    arrow.set("model", geo);
                    has_arrow = true;
                }
                _ => unreachable!(),
            }
        }
        let mut main_animations = V::object();
        let mut arrow_animations = V::object();
        for (kind, mut file) in match animations {
            V::Object(v) => v,
            _ => unreachable!(),
        } {
            if file.is_null() {
                continue;
            }
            let k = kind.parse::<u32>().unwrap();
            file.set("animType", k as i32);
            if !anim_hashes.get(&kind).is_null() {
                file.set("fileHash", anim_hashes.get(&kind).clone());
            }
            if k == 5 {
                arrow_animations.set("arrow", file);
                has_arrow = true;
            } else {
                main_animations.insert(animation_key(k)?, file)?;
            }
        }
        main.set("animationFiles", main_animations);
        arrow.set("animationFiles", arrow_animations);
        let normalize = |name: &str| -> String {
            if self.version == 1 {
                if name == "arrow.png" {
                    "/ARROW\\".into()
                } else {
                    name.strip_suffix(".png").unwrap_or(name).into()
                }
            } else {
                name.into()
            }
        };
        let mut main_textures = V::object();
        let mut arrow_textures = V::object();
        for (source, mut image) in match textures {
            V::Object(v) => v,
            _ => unreachable!(),
        } {
            let name = normalize(&source);
            image.set("name", name.clone());
            let hash = texture_hashes
                .entries()
                .iter()
                .find(|(k, _)| normalize(k) == name)
                .map(|(_, v)| v)
                .unwrap_or(&V::Null);
            if !hash.is_null() {
                image.set("hash", hash.get("hash").clone());
                let mut subs = image.take("subTextures");
                if let V::List(ref mut entries) = subs {
                    for sub in entries {
                        let key = (sub.get("specularType").number() as i32).to_string();
                        let value = hash.get("pbr").get(&key);
                        if !value.is_null() {
                            sub.set("hash", value.clone());
                        }
                    }
                }
                if !subs.is_null() {
                    image.set("subTextures", subs);
                }
            }
            if name == "/ARROW\\" {
                arrow_textures.insert(name, image)?;
                has_arrow = true;
            } else {
                main_textures.insert(name, image)?;
            }
        }
        if !info {
            let geo = main.get("mainModel");
            if !geo.is_null() {
                props.set("heightScale", geo.get("unkFloat1").clone());
                props.set("widthScale", geo.get("unkFloat2").clone());
            }
            if let Some((name, _)) = main_textures.entries().first() {
                props.set("defaultTexture", name.clone());
            }
            if !geo.get("extraInfo").is_null() {
                model.set("metadata", geo.get("extraInfo").clone());
                props.set("isFree", geo.get("extraInfoFree").clone());
                let mut extras = V::object();
                for (i, name) in geo.get("extraAnimationNames").items().iter().enumerate() {
                    extras.set(format!("extra{i}"), name.clone());
                }
                props.set("extraAnimations", extras);
            } else {
                let mut extras = V::object();
                for i in 0..8 {
                    extras.set(format!("extra{i}"), "");
                }
                props.set("extraAnimations", extras);
            }
        }
        main.set("textures", main_textures);
        arrow.set("textures", arrow_textures);
        model.set("mainEntity", main);
        model.set("properties", props);
        if has_arrow {
            let mut targets = V::object();
            targets.set("minecraft:arrow", arrow);
            model.set("projectiles", targets);
        }
        Self::assign_avatars(model, avatars, false)?;
        Ok(())
    }
}
impl<'a> Decoder<'a> {
    pub fn decode(bytes: &'a [u8], format: i32) -> Result<V> {
        let mut r = Reader::new(bytes)?;
        let sync = format != 0;
        let version = if sync { format as u32 } else { r.dword()? };
        if !(1..=32).contains(&version) || sync && version < 27 {
            return Err(format!("unsupported format {version}"));
        }
        let mut d = Self { r, version, sync };
        let mut model = object([
            ("formatVersion", (version as i32).into()),
            ("mainEntity", entity()),
            ("vehicles", V::object()),
            ("projectiles", V::object()),
            ("soundFiles", V::object()),
            ("functionFiles", V::object()),
            ("languageFiles", V::object()),
            ("metadata", V::object()),
            (
                "properties",
                object([
                    ("originVer", "0.0.0".into()),
                    ("stableModelId", "".into()),
                    ("defaultTexture", "".into()),
                ]),
            ),
            ("footer", V::object()),
        ]);
        if version < 19 {
            d.legacy(&mut model)?;
        } else {
            d.modern(&mut model)?;
        }
        let mut footer = model.take("footer");
        if sync {
            if d.r.remaining() > 0 {
                let flag = d.r.var()?;
                footer.set("unkInt1", flag as i32);
                if flag != 0 {
                    footer.set("rand", d.r.string()?);
                }
                footer.set("time", d.r.long()? as i64);
                if flag != 0 {
                    footer.set("extra", d.r.string()?);
                    footer.set("unkInt2", d.r.var()? as i32);
                }
            }
        } else {
            footer.set("unkInt1", 0);
            if version >= 6 && d.r.optional()? {
                footer.set("unkInt1", 1);
                footer.set("rand", d.r.string()?);
                footer.set("time", d.r.long()? as i64);
                footer.set("extra", d.r.string()?);
            }
            if version >= 19 {
                footer.set("orderInfo", d.r.string()?);
            }
            let hash = model.get("properties").get("sha256").text();
            if hash.len() != 32 || !hash.bytes().all(|b| b.is_ascii_hexdigit()) {
                return Err("invalid model hash".into());
            }
        }
        model.set("footer", footer);
        if d.r.remaining() != 0 {
            return Err(format!("trailing plaintext at {}", d.r.pos));
        }
        Ok(model)
    }
    fn geometry(&mut self) -> Result<V> {
        let mut bones = V::list();
        for _ in 0..self.r.count(65_536)? {
            let mut bone = V::object();
            bone.set("parentName", self.r.string()?);
            let mut cubes = V::list();
            for _ in 0..self.r.size()? {
                let mut cube = V::object();
                let mut faces = V::list();
                let n = if self.version == 5 && !self.sync {
                    1
                } else {
                    self.r.count(6)?
                };
                for _ in 0..n {
                    let normal = self.r.vector()?;
                    let mut positions = V::list();
                    let mut u = Vec::new();
                    let mut v = Vec::new();
                    for _ in 0..4 {
                        positions.push(self.r.vector()?);
                        u.push(self.r.float()?);
                        v.push(self.r.float()?);
                    }
                    faces.push(object([
                        ("normal", normal),
                        ("positions", positions),
                        ("u", V::Floats(u)),
                        ("v", V::Floats(v)),
                    ]));
                }
                cube.set("faces", faces);
                if self.version != 5 || self.sync {
                    for key in ["unkInt1", "unkInt2", "unkInt3"] {
                        cube.set(
                            key,
                            if self.sync {
                                self.r.var()? as i32
                            } else {
                                self.r.boolean()? as i32
                            },
                        );
                    }
                }
                cubes.push(cube);
            }
            bone.set("cubes", cubes);
            bone.set("name", self.r.string()?);
            for key in ["unkPad1", "unkPad2", "unkPad3", "unkPad4", "unkPad5"] {
                bone.set(
                    key,
                    if self.sync {
                        self.r.var()? as i32
                    } else {
                        self.r.boolean()? as i32
                    },
                );
            }
            bone.set("pivot", self.r.vector()?);
            bone.set("rotation", self.r.vector()?);
            bones.push(bone);
        }
        let mut geo = object([("bones", bones)]);
        geo.set("identifier", self.r.string()?);
        for key in [
            "textureHeight",
            "textureWidth",
            "visibleBoundsHeight",
            "visibleBoundsWidth",
        ] {
            geo.set(key, self.r.float()?);
        }
        let n = self.r.size()?;
        if n > self.r.remaining() / 4 {
            return Err("truncated bounds offset".into());
        }
        let mut offsets = Vec::new();
        for _ in 0..n {
            offsets.push(self.r.float()?);
        }
        geo.set("visibleBoundsOffset", V::Floats(offsets));
        geo.set("unkFloat1", self.r.float()?);
        geo.set("unkFloat2", self.r.float()?);
        if self.r.optional()? {
            let name = self.r.string()?;
            let tips = self.r.string()?;
            geo.set("extraAnimationNames", self.r.strings()?);
            let mut authors = V::list();
            for name in self.r.strings()?.items() {
                authors.push(object([("name", name.clone())]));
            }
            let license = self.r.string()?;
            geo.set(
                "extraInfo",
                object([
                    ("name", name.into()),
                    ("tips", tips.into()),
                    ("authors", authors),
                    ("licenseType", license.into()),
                ]),
            );
            geo.set("extraInfoFree", self.r.boolean()?);
        }
        if self.sync {
            for key in ["footerPad1", "footerPad2", "footerPad3"] {
                geo.set(key, self.r.var()? as i32);
            }
        } else {
            geo.set("scriptVariables", self.r.string_map()?);
            geo.set("initialize", self.r.strings()?);
            geo.set("preAnimation", self.r.strings()?);
            if self.version == 5 {
                geo.set("v5GlobalCubeCount", self.r.var()? as i32);
            }
        }
        Ok(geo)
    }
    fn molang(&mut self, active: bool) -> Result<V> {
        match self.r.var()? {
            0 if !active => Ok(V::Null),
            1 => Ok(self.r.float()?.into()),
            2 => Ok(self.r.string()?.into()),
            _ => Err("invalid active Molang variant".into()),
        }
    }
    fn channel(&mut self) -> Result<V> {
        let mut frames = V::list();
        for _ in 0..self.r.size()? {
            let time = self.r.float()? / 20.0;
            let mode = self.r.var()?;
            let mut first = V::list();
            for _ in 0..3 {
                first.push(self.molang(true)?);
            }
            let pre = self.r.optional()?;
            let mut frame = object([
                ("timestamp", time.into()),
                ("interpolationMode", (mode as i32).into()),
                ("hasPreData", pre.into()),
            ]);
            if pre {
                frame.set("preData", first);
                let mut post = V::list();
                for _ in 0..3 {
                    post.push(self.molang(true)?);
                }
                frame.set("postData", post);
            } else {
                frame.set("postData", first);
            }
            frames.push(frame);
        }
        Ok(frames)
    }
    fn animations(&mut self) -> Result<V> {
        let mut animations = V::object();
        for _ in 0..self.r.size()? {
            let name = self.r.string()?;
            let mut anim = object([("name", name.clone().into())]);
            anim.set("length", self.r.float()? / 20.0);
            anim.set("loopMode", self.r.var()? as i32);
            if self.version >= 10 {
                if self.sync {
                    anim.set("unkInt1", self.r.var()? as i32);
                    anim.set("unkInt2", self.r.var()? as i32);
                    for _ in 0..self.r.size()? {
                        anim.set("blendWeight", self.molang(true)?);
                    }
                    anim.set("unkInt4", self.r.var()? as i32);
                } else {
                    for key in ["startDelay", "loopDelay", "blendWeight"] {
                        if self.r.optional()? {
                            anim.set(key, self.molang(key == "blendWeight")?);
                        }
                    }
                    if self.r.optional()? {
                        anim.set("overridePrevious", self.r.boolean()?);
                    }
                }
            }
            let mut bones = V::list();
            for _ in 0..self.r.size()? {
                let mut bone = object([("boneName", self.r.string()?.into())]);
                for key in ["rotation", "position", "scale"] {
                    bone.set(key, self.channel()?);
                }
                bones.push(bone);
            }
            anim.set("boneAnimations", bones);
            let mut events = V::list();
            for _ in 0..self.r.size()? {
                let statements = self.r.strings()?;
                events.push(object([
                    ("events", statements),
                    ("timestamp", (self.r.float()? / 20.0).into()),
                ]));
            }
            anim.set("timelineEvents", events);
            if self.version >= 11 || self.sync {
                let mut sounds = V::list();
                for _ in 0..self.r.size()? {
                    sounds.push(object([
                        ("effectName", self.r.string()?.into()),
                        ("timestamp", (self.r.float()? / 20.0).into()),
                    ]));
                }
                anim.set("soundEffects", sounds);
            }
            if self.sync {
                for key in ["animSpeed", "animTimeUpdate"] {
                    if self.r.optional()? {
                        anim.set(key, self.r.string()?);
                    }
                }
            }
            animations.insert(name, anim)?;
        }
        Ok(object([
            ("animations", animations),
            ("fileHash", "".into()),
            ("animType", 0.into()),
        ]))
    }
    fn controller(&mut self) -> Result<V> {
        let mut controllers = V::object();
        for _ in 0..self.r.size()? {
            let name = self.r.string()?;
            let initial = self.r.string()?;
            let mut states = V::list();
            let mut state_names = std::collections::HashSet::new();
            for _ in 0..self.r.size()? {
                let state_name = self.r.string()?;
                if !state_names.insert(state_name.clone()) {
                    return Err("duplicate state name".into());
                }
                let mut state = object([("name", state_name.into())]);
                for (key, map_key) in [
                    ("animationEntries", "animations"),
                    ("transitionEntries", "transitions"),
                ] {
                    let mut entries = V::list();
                    let mut map = V::object();
                    for _ in 0..self.r.size()? {
                        let k = self.r.string()?;
                        let v = self.r.string()?;
                        map.set(k.clone(), v.clone());
                        entries.push(object([("name", k.into()), ("value", v.into())]));
                    }
                    state.set(key, entries);
                    state.set(map_key, map);
                }
                state.set("onEntry", self.r.strings()?);
                state.set("onExit", self.r.strings()?);
                if self.version < 15 || self.r.optional()? {
                    state.set("blendTransitionValue", self.r.float()?);
                } else {
                    let mut map = V::object();
                    for _ in 0..self.r.size()? {
                        let k = self.r.float()?;
                        map.insert(k.to_string(), self.r.float()?)?;
                    }
                    state.set("blendTransitions", map);
                }
                state.set("blendViaShortestPath", self.r.boolean()?);
                if self.version >= 28 || self.sync {
                    state.set("soundEffects", self.r.strings()?);
                }
                states.push(state);
            }
            controllers.insert(
                name.clone(),
                object([
                    ("animationName", name.into()),
                    ("initialState", initial.into()),
                    ("states", states),
                ]),
            )?;
        }
        Ok(object([("controllers", controllers)]))
    }
    fn controllers(&mut self, named: bool) -> Result<V> {
        let mut files = V::list();
        for _ in 0..self.r.size()? {
            let name = if named {
                self.r.string()?
            } else {
                String::new()
            };
            let hash = self.r.string()?;
            let mut file = self.controller()?;
            file.set("name", name);
            file.set("hash", hash);
            files.push(file);
        }
        Ok(files)
    }
    fn image(&mut self, hashed: bool, legacy: bool, texture: bool) -> Result<V> {
        let mut image = V::object();
        if hashed {
            image.set("hash", self.r.string()?);
        }
        let data = self.r.blob(66 * 1024 * 1024)?;
        let width = self.r.var()?;
        let height = self.r.var()?;
        let encoding = if self.sync || !legacy && self.version >= 23 {
            self.r.var()? as i32
        } else {
            -1
        };
        let frames = if self.sync || !legacy && self.version >= 23 {
            self.r.var()?
        } else {
            1
        };
        if width == 0 || height == 0 || width > 4096 || height > 4096 || frames != 1 {
            return Err("invalid image dimensions or frame count".into());
        }
        if let V::Bytes(ref bytes) = data {
            if (encoding == -1 || encoding == 1)
                && bytes.len() != width as usize * height as usize * 4
            {
                return Err("invalid RGBA byte length".into());
            }
        }
        if encoding != -1 && !(1..=5).contains(&encoding) {
            return Err("invalid image encoding".into());
        }
        image.set("data", data);
        image.set("width", width as i32);
        image.set("height", height as i32);
        image.set(
            if texture { "imageFormat" } else { "format" },
            if encoding == 1 { -1 } else { encoding },
        );
        image.set("unknownFlag", frames as i32);
        Ok(image)
    }
    fn pbr(&mut self, image: &mut V, hashed: bool, legacy: bool) -> Result<()> {
        let mut components = V::list();
        let mut seen = std::collections::HashSet::new();
        for _ in 0..self.r.size()? {
            let role = self.r.var()?;
            if !seen.insert(role) {
                return Err("duplicate PBR role".into());
            }
            let mut sub = self.image(hashed, legacy, true)?;
            sub.set("specularType", role as i32);
            components.push(sub);
        }
        image.set("subTextures", components);
        Ok(())
    }
    fn metadata(&mut self) -> Result<V> {
        let mut meta = V::object();
        for key in ["name", "tips", "licenseType", "licenseDescription"] {
            meta.set(key, self.r.string()?);
        }
        let mut authors = V::list();
        for _ in 0..self.r.size()? {
            let mut a = object([
                ("name", self.r.string()?.into()),
                ("role", self.r.string()?.into()),
                ("contacts", self.r.string_map()?),
            ]);
            a.set("comment", self.r.string()?);
            authors.push(a);
        }
        meta.set("authors", authors);
        meta.set("links", self.r.string_map()?);
        Ok(meta)
    }
    fn properties(&mut self, props: &mut V) -> Result<()> {
        let keys = if self.sync {
            ["widthScale", "heightScale"]
        } else {
            ["heightScale", "widthScale"]
        };
        for key in keys {
            props.set(key, self.r.float()?);
        }
        props.set("extraAnimations", self.r.string_map()?);
        if self.version >= 12 || self.sync {
            let mut buttons = V::list();
            for _ in 0..self.r.size()? {
                let mut button = V::object();
                for key in ["id", "name", "sound"] {
                    button.set(key, self.r.string()?);
                }
                let mut forms = V::list();
                for _ in 0..self.r.size()? {
                    let mut form = V::object();
                    for key in ["type", "title", "description", "defaultValue"] {
                        form.set(key, self.r.string()?);
                    }
                    for key in ["step", "min", "max"] {
                        form.set(key, self.r.float()?);
                    }
                    form.set("labels", self.r.string_map()?);
                    forms.push(form);
                }
                button.set("forms", forms);
                buttons.push(button);
            }
            props.set("extraAnimationButtons", buttons);
            let mut groups = V::list();
            for _ in 0..self.r.size()? {
                groups.push(object([
                    ("id", self.r.string()?.into()),
                    ("extras", self.r.string_map()?),
                ]));
            }
            props.set("extraAnimationClassifies", groups);
        }
        props.set("defaultTexture", self.r.string()?);
        props.set("previewAnimation", self.r.string()?);
        props.set("isFree", self.r.boolean()?);
        for (gate, key) in [
            (8, "renderLayersFirst"),
            (13, "allCutout"),
            (14, "disablePreviewRotation"),
            (17, "guiNoLighting"),
            (32, "mergeMultilineExpr"),
        ] {
            if self.version >= gate {
                props.set(key, self.r.boolean()?);
            }
        }
        if self.version >= 20 {
            props.set("guiForeground", self.r.string()?);
            props.set("guiBackground", self.r.string()?);
        }
        Ok(())
    }
    fn sounds(&mut self, hashed: bool) -> Result<V> {
        let mut sounds = V::object();
        for _ in 0..self.r.size()? {
            let name = self.r.string()?;
            let hash = if hashed {
                self.r.string()?
            } else {
                String::new()
            };
            let data = self.r.blob(4 * 1024 * 1024)?;
            sounds.insert(name, object([("hash", hash.into()), ("data", data)]))?;
        }
        Ok(sounds)
    }
    fn replacements(&mut self, category: &str) -> Result<V> {
        let mut targets = Vec::new();
        let mut names = HashSet::new();
        for index in 0..self.r.size()? {
            let mut name = if self.version < 27 {
                self.r.string()?
            } else {
                format!("{category}_{index}")
            };
            let mut target = entity();
            let mut animations = V::object();
            let count = if self.sync {
                self.r.size()?
            } else {
                self.r.optional()? as usize
            };
            for _ in 0..count {
                let hash = self.r.string()?;
                let mut file = self.animations()?;
                file.set("fileHash", hash);
                animations.set(category, file);
            }
            target.set("animationFiles", animations);
            if self.sync {
                target.set("animationControllerFiles", self.controllers(false)?);
            } else if self.version >= 22 && self.r.optional()? {
                let hash = self.r.string()?;
                let mut file = self.controller()?;
                file.set("hash", hash);
                target.set("animationControllerFiles", V::List(vec![file]));
            }
            let mut image = self.image(true, false, true)?;
            let texture_name = format!("base_texture_{index}");
            image.set("name", texture_name.clone());
            self.pbr(&mut image, true, false)?;
            let mut textures = V::object();
            textures.set(texture_name, image);
            target.set("textures", textures);
            let hash = self.r.string()?;
            let mut geo = self.geometry()?;
            geo.set("sha256", hash);
            target.set("model", geo);
            let matches = if self.version >= 27 {
                self.r.strings()?
            } else {
                V::List(vec![name.clone().into()])
            };
            if self.sync && matches.items().len() == 1 {
                name = matches.items()[0].text().into();
            }
            // decoder.cc:1184-1197 and projector.cc:892-911. v27+ target order is independent
            // of repeated matches. Mirror YSMBinaryDeserializer's slot key on a sync collision.
            // Pre-v27 source maps still reject duplicate names. Avoid rescanning the target
            // vector for every insertion.
            if !names.insert(name.clone()) {
                if !self.sync || self.version < 27 {
                    return Err(format!("duplicate map key: {name}"));
                }
                let slot = format!("{category}_{index}");
                name = slot.clone();
                let mut suffix = 1;
                while !names.insert(name.clone()) {
                    name = format!("{slot}_{suffix}");
                    suffix += 1;
                }
            }
            target.set("matchIds", matches);
            target.set("identifier", name.clone());
            targets.push((name, target));
        }
        Ok(V::Object(targets))
    }
    fn avatars(&mut self, model: &mut V, legacy: bool) -> Result<()> {
        let mut avatars = V::object();
        for _ in 0..self.r.size()? {
            let name = self.r.string()?;
            let mut image = self.image(false, legacy, false)?;
            image.set("name", name.clone());
            avatars.insert(name, image)?;
        }
        Self::assign_avatars(model, avatars, self.sync)
    }
    fn assign_avatars(model: &mut V, mut avatars: V, sync: bool) -> Result<()> {
        let mut meta = model.take("metadata");
        let mut authors = meta.take("authors");
        let mut extra = V::list();
        if sync {
            for (index, (_, image)) in avatars.entries().iter().enumerate() {
                let name = image.get("name").text();
                if let V::List(ref mut values) = authors {
                    let exact = values.iter().position(|a| {
                        !name.is_empty()
                            && a.get("name").text() == name
                            && a.get("avatarImage").is_null()
                    });
                    let slot = exact.or_else(|| {
                        if index < values.len() && values[index].get("avatarImage").is_null() {
                            Some(index)
                        } else {
                            None
                        }
                    });
                    if let Some(i) = slot {
                        values[i].set("avatar", name);
                        values[i].set("avatarImage", image.clone());
                        continue;
                    }
                }
                extra.push(image.clone());
            }
        } else {
            if let V::List(ref mut values) = authors {
                for author in values {
                    let name = author.get("name").text().to_owned();
                    let image = avatars.take(&name);
                    if !image.is_null() {
                        author.set("avatar", image.get("name").clone());
                        author.set("avatarImage", image);
                    }
                }
            }
            if !avatars.entries().is_empty() {
                return Err("avatar has no matching author".into());
            }
        }
        meta.set("extraAvatars", extra);
        if !authors.is_null() {
            meta.set("authors", authors);
        }
        model.set("metadata", meta);
        Ok(())
    }
}
