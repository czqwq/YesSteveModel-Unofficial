//! Upstream d8bddc21 decoder.cc:243-278: canonical primitives and field-specific limits.
//! Collection counts have no aggregate budget; valid large animation graphs are not rejected.
use super::value::{Result, Value};
pub struct Reader<'a> {
    data: &'a [u8],
    pub pos: usize,
}
impl<'a> Reader<'a> {
    pub fn new(data: &'a [u8]) -> Result<Self> {
        Ok(Self { data, pos: 0 })
    }
    pub fn remaining(&self) -> usize {
        self.data.len() - self.pos
    }
    pub fn starts_with(&self, prefix: &[u8]) -> bool {
        self.data[self.pos..].starts_with(prefix)
    }
    pub fn bytes(&mut self, n: usize) -> Result<&'a [u8]> {
        let end = self.pos.checked_add(n).ok_or("byte count overflow")?;
        let v = self
            .data
            .get(self.pos..end)
            .ok_or_else(|| format!("truncated input at {}", self.pos))?;
        self.pos = end;
        Ok(v)
    }
    pub fn byte(&mut self) -> Result<u8> {
        Ok(self.bytes(1)?[0])
    }
    pub fn boolean(&mut self) -> Result<bool> {
        match self.byte()? {
            0 => Ok(false),
            1 => Ok(true),
            _ => Err("invalid boolean".into()),
        }
    }
    pub fn var(&mut self) -> Result<u32> {
        Ok(self.var64(5, 0xf0)? as u32)
    }
    pub fn long(&mut self) -> Result<u64> {
        self.var64(10, 0xfe)
    }
    fn var64(&mut self, n: usize, mask: u8) -> Result<u64> {
        let mut value = 0;
        for i in 0..n {
            let b = self.byte()?;
            if i == n - 1 && b & mask != 0 {
                return Err("varint overflow".into());
            }
            value |= ((b & 127) as u64) << (i * 7);
            if b & 128 == 0 {
                if i > 0 && b == 0 {
                    return Err("noncanonical varint".into());
                }
                return Ok(value);
            }
        }
        Err("unterminated varint".into())
    }
    pub fn optional(&mut self) -> Result<bool> {
        match self.var()? {
            0 => Ok(false),
            1 => Ok(true),
            _ => Err("invalid optional tag".into()),
        }
    }
    pub fn float(&mut self) -> Result<f32> {
        Ok(f32::from_le_bytes(self.bytes(4)?.try_into().unwrap()))
    }
    pub fn dword(&mut self) -> Result<u32> {
        Ok(u32::from_le_bytes(self.bytes(4)?.try_into().unwrap()))
    }
    pub fn count(&mut self, limit: usize) -> Result<usize> {
        let n = self.var()? as usize;
        if n > limit {
            return Err("collection exceeds field limit".into());
        }
        Ok(n)
    }
    pub fn size(&mut self) -> Result<usize> {
        self.count(u32::MAX as usize)
    }
    pub fn blob(&mut self, limit: usize) -> Result<Value> {
        let n = self.var()? as usize;
        if n > limit {
            return Err("byte budget exceeded".into());
        }
        Ok(Value::Bytes(self.bytes(n)?.into()))
    }
    pub fn string(&mut self) -> Result<String> {
        let n = self.var()? as usize;
        if n > 16 * 1024 * 1024 {
            return Err("string exceeds limit".into());
        }
        String::from_utf8(self.bytes(n)?.to_vec()).map_err(|_| "invalid UTF-8".into())
    }
    pub fn vector(&mut self) -> Result<Value> {
        Ok(Value::Floats(vec![
            self.float()?,
            self.float()?,
            self.float()?,
        ]))
    }
    pub fn strings(&mut self) -> Result<Value> {
        let mut v = Value::list();
        for _ in 0..self.size()? {
            v.push(self.string()?);
        }
        Ok(v)
    }
    pub fn string_map(&mut self) -> Result<Value> {
        let mut v = Value::object();
        for _ in 0..self.size()? {
            let k = self.string()?;
            v.insert(k, self.string()?)?;
        }
        Ok(v)
    }
}

#[cfg(test)]
mod tests {
    use super::Reader;

    #[test]
    fn independent_collections_do_not_share_an_aggregate_budget() {
        // Two legal counts whose total exceeds the old 1,048,576 ceiling.
        let bytes = [0x80, 0x80, 0x40, 0x80, 0x80, 0x40];
        let mut reader = Reader::new(&bytes).unwrap();
        assert_eq!(reader.size().unwrap(), 1_048_576);
        assert_eq!(reader.size().unwrap(), 1_048_576);
    }

    #[test]
    fn unrestricted_count_preserves_the_full_u32_range() {
        let mut reader = Reader::new(&[0xff, 0xff, 0xff, 0xff, 0x0f]).unwrap();
        assert_eq!(reader.size().unwrap(), u32::MAX as usize);
    }

    #[test]
    fn bone_and_face_limits_still_reject_oversized_counts() {
        assert!(Reader::new(&[7]).unwrap().count(6).is_err());
        assert!(Reader::new(&[0x81, 0x80, 4])
            .unwrap()
            .count(65_536)
            .is_err());
    }
}
