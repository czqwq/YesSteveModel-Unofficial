//! Ordered native resource graph. Large lists remain behind the owner handle across JNI.
use std::sync::Arc;

#[derive(Clone, Debug)]
pub enum Value {
    Null,
    Bool(bool),
    Int(i64),
    Float(f32),
    String(String),
    Bytes(Arc<[u8]>),
    Floats(Vec<f32>),
    List(Vec<Value>),
    Object(Vec<(String, Value)>),
}
pub type Result<T> = std::result::Result<T, String>;
impl Value {
    pub fn object() -> Self {
        Self::Object(Vec::new())
    }
    pub fn list() -> Self {
        Self::List(Vec::new())
    }
    pub fn get(&self, key: &str) -> &Value {
        match self {
            Self::Object(v) => v
                .iter()
                .find(|(k, _)| k == key)
                .map(|(_, v)| v)
                .unwrap_or(&Self::Null),
            Self::List(v) => key
                .parse::<usize>()
                .ok()
                .and_then(|i| v.get(i))
                .unwrap_or(&Self::Null),
            _ => &Self::Null,
        }
    }
    pub fn set(&mut self, key: impl Into<String>, value: impl Into<Value>) {
        let key = key.into();
        let value = value.into();
        if let Self::Object(v) = self {
            if let Some((_, old)) = v.iter_mut().find(|(k, _)| *k == key) {
                *old = value;
            } else {
                v.push((key, value));
            }
        } else {
            panic!("not an object");
        }
    }
    pub fn insert(&mut self, key: impl Into<String>, value: impl Into<Value>) -> Result<()> {
        let key = key.into();
        if self.entries().iter().any(|(k, _)| k == &key) {
            return Err(format!("duplicate map key: {key}"));
        }
        self.set(key, value);
        Ok(())
    }
    pub fn push(&mut self, value: impl Into<Value>) {
        if let Self::List(v) = self {
            v.push(value.into());
        } else {
            panic!("not a list");
        }
    }
    pub fn take(&mut self, key: &str) -> Value {
        if let Self::Object(v) = self {
            if let Some(i) = v.iter().position(|(k, _)| k == key) {
                return v.remove(i).1;
            }
        }
        Self::Null
    }
    pub fn entries(&self) -> &[(String, Value)] {
        if let Self::Object(v) = self {
            v
        } else {
            &[]
        }
    }
    pub fn items(&self) -> &[Value] {
        if let Self::List(v) = self {
            v
        } else {
            &[]
        }
    }
    pub fn text(&self) -> &str {
        if let Self::String(v) = self {
            v
        } else {
            ""
        }
    }
    pub fn number(&self) -> f64 {
        match self {
            Self::Float(v) => *v as f64,
            Self::Int(v) => *v as f64,
            _ => 0.0,
        }
    }
    pub fn boolean(&self) -> bool {
        matches!(self, Self::Bool(true))
    }
    pub fn floats(&self) -> &[f32] {
        if let Self::Floats(v) = self {
            v
        } else {
            &[]
        }
    }
    pub fn is_null(&self) -> bool {
        matches!(self, Self::Null)
    }
    pub fn at(&self, path: &str) -> &Value {
        if path.is_empty() {
            return self;
        }
        path.strip_prefix('/')
            .unwrap_or(path)
            .split('/')
            .fold(self, |v, k| v.get(&k.replace("~1", "/").replace("~0", "~")))
    }
}
impl From<&str> for Value {
    fn from(v: &str) -> Self {
        Self::String(v.into())
    }
}
impl From<String> for Value {
    fn from(v: String) -> Self {
        Self::String(v)
    }
}
impl From<i32> for Value {
    fn from(v: i32) -> Self {
        Self::Int(v as i64)
    }
}
impl From<i64> for Value {
    fn from(v: i64) -> Self {
        Self::Int(v)
    }
}
impl From<f32> for Value {
    fn from(v: f32) -> Self {
        Self::Float(v)
    }
}
impl From<bool> for Value {
    fn from(v: bool) -> Self {
        Self::Bool(v)
    }
}
pub fn object(fields: impl IntoIterator<Item = (&'static str, Value)>) -> Value {
    Value::Object(fields.into_iter().map(|(k, v)| (k.into(), v)).collect())
}
