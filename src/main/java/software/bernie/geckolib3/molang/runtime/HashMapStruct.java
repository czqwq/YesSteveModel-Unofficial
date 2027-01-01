package software.bernie.geckolib3.molang.runtime;

import it.unimi.dsi.fastutil.ints.Int2ReferenceMap;
import software.bernie.geckolib3.molang.util.PooledStringHashMap;
import software.bernie.geckolib3.molang.util.StringPool;

public class HashMapStruct implements Struct {

    private final PooledStringHashMap<Object> properties;
    private final boolean isRightValue;

    public HashMapStruct() {
        this(false);
    }

    public HashMapStruct(boolean isRightValue) {
        this.properties = new PooledStringHashMap<>(4);
        this.isRightValue = isRightValue;
    }

    private HashMapStruct(PooledStringHashMap<Object> properties) {
        this.properties = properties;
        this.isRightValue = false;
    }

    @Override
    public Object getProperty(int name) {
        return properties.get(name);
    }

    @Override
    public void putProperty(int name, Object value) {
        properties.put(name, value);
    }

    @Override
    public Struct copy() {
        if (isRightValue) {
            return new HashMapStruct(properties);
        } else {
            return new HashMapStruct(new PooledStringHashMap<>(properties));
        }
    }

    @Override
    public String toString() {
        StringBuilder builder = new StringBuilder();
        builder.append("struct{");
        boolean first = true;
        for (Int2ReferenceMap.Entry<Object> entry : properties.int2ReferenceEntrySet()) {
            if (!first) {
                builder.append(", ");
            }
            first = false;
            builder.append(
                String.format(
                    "%s=%s",
                    StringPool.getString(entry.getIntKey()),
                    entry.getValue() == null ? "null"
                        : entry.getValue()
                            .toString()));
        }
        builder.append("}");
        return builder.toString();
    }
}
