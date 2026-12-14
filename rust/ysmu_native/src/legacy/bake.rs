//! Decoded geometry -> existing native bake without JSON or Java vertices.
//! Native projector.cc:320-482 projects the same per-bone vertices; the host coordinate
//! adaptation is RawYsmModelAdapter.createBonePojo/createPolyMeshPojo.
use super::value::{Result, Value as V};
use crate::geometry::{bake::bake_resource, model::BakedGeometry, schema::*};
pub fn bake(model: &V, geo: &V, include: bool) -> Result<BakedGeometry> {
    if geo.is_null() {
        return Err("missing decoded geometry".into());
    }
    let props = model.get("properties");
    let mut properties: ModelProperties = serde_json::from_str("{}").map_err(|e| e.to_string())?;
    properties.identifier = Some(if geo.get("identifier").text().trim().is_empty() {
        "geometry.ysmu.generated".into()
    } else {
        geo.get("identifier").text().into()
    });
    let positive = |key: &str| {
        let x = geo.get(key).number();
        if x > 0.0 {
            x
        } else {
            64.0
        }
    };
    properties.texture_width = Some(positive("textureWidth"));
    properties.texture_height = Some(positive("textureHeight"));
    if geo.get("visibleBoundsWidth").number() > 0.0 {
        properties.visible_bounds_width = Some(geo.get("visibleBoundsWidth").number());
    }
    if geo.get("visibleBoundsHeight").number() > 0.0 {
        properties.visible_bounds_height = Some(geo.get("visibleBoundsHeight").number());
    }
    if !geo.get("visibleBoundsOffset").floats().is_empty() {
        properties.visible_bounds_offset = Some(
            geo.get("visibleBoundsOffset")
                .floats()
                .iter()
                .map(|v| *v as f64)
                .collect(),
        );
    }
    properties.force_culling = Some(props.get("allCutout").boolean());
    if include {
        properties.height_scale = Some(if props.get("heightScale").is_null() {
            0.7
        } else {
            props.get("heightScale").number()
        });
        properties.width_scale = Some(if props.get("widthScale").is_null() {
            0.7
        } else {
            props.get("widthScale").number()
        });
        properties.render_layers_first = Some(props.get("renderLayersFirst").boolean());
        let texture = props.get("defaultTexture").text();
        if !texture.is_empty() {
            properties.default_texture = Some(texture.into());
        }
        let metadata = model.get("metadata");
        let mut extra: ExtraInfo = serde_json::from_str("{}").map_err(|e| e.to_string())?;
        extra.name = Some(metadata.get("name").text().into());
        extra.tips = Some(metadata.get("tips").text().into());
        let authors: Vec<String> = metadata
            .get("authors")
            .items()
            .iter()
            .filter_map(|a| {
                let name = a.get("name").text();
                if name.trim().is_empty() {
                    None
                } else {
                    let role = a.get("role").text();
                    Some(if role.trim().is_empty() {
                        name.into()
                    } else {
                        format!("{name} ({role})")
                    })
                }
            })
            .collect();
        if !authors.is_empty() {
            extra.authors = Some(authors);
        }
        let license = metadata.get("licenseType").text();
        let license = if license.trim().is_empty() {
            metadata.get("licenseDescription").text()
        } else {
            license
        };
        if !license.trim().is_empty() {
            extra.license = Some(license.into());
        }
        properties.extra_info = Some(extra);
    }
    let mut bones = Vec::new();
    for source in geo.get("bones").items() {
        let mut bone: Bone = serde_json::from_str("{}").map_err(|e| e.to_string())?;
        let name = source.get("name").text();
        bone.name = Some(if name.trim().is_empty() {
            "bone".into()
        } else {
            name.into()
        });
        let parent = source.get("parentName").text();
        if !parent.trim().is_empty() {
            bone.parent = Some(parent.into());
        }
        let p = source.get("pivot").floats();
        let r = source.get("rotation").floats();
        if p.len() != 3 || r.len() != 3 {
            return Err("invalid bone transform".into());
        }
        bone.pivot = Some(vec![-p[0] as f64, p[1] as f64, p[2] as f64]);
        bone.rotation = Some(vec![
            -(r[0] as f64).to_degrees(),
            -(r[1] as f64).to_degrees(),
            (r[2] as f64).to_degrees(),
        ]);
        let mut positions = Vec::new();
        let mut normals = Vec::new();
        let mut uvs = Vec::new();
        for cube in source.get("cubes").items() {
            for face in cube.get("faces").items() {
                let normal = face.get("normal").floats();
                let u = face.get("u").floats();
                let v = face.get("v").floats();
                for (i, position) in face.get("positions").items().iter().enumerate() {
                    positions.extend(position.floats().iter().map(|x| *x as f64));
                    normals.extend(normal.iter().map(|x| *x as f64));
                    uvs.push(u[i] as f64);
                    uvs.push(v[i] as f64);
                }
            }
        }
        if !positions.is_empty() {
            bone.poly_mesh = Some(PolyMesh {
                normalized_uvs: Some(true),
                polys: Some(PolysUnion::Kind("quad_list".into())),
                positions: Some(positions),
                normals: Some(normals),
                uvs: Some(uvs),
            });
        }
        bones.push(bone);
    }
    bake_resource(
        &RawGeoModel {
            format_version: Some("1.12.0".into()),
            minecraft_geometry: Some(vec![MinecraftGeometry {
                bones: Some(bones),
                cape: None,
                description: Some(properties),
            }]),
        },
        false,
    )
}
