// S-03: checked - the classifier mirrors 1.20.1's ConditionArmor (slot names head/chest/legs/feet mapped to the
// 1.7.10 EntityPlayer#getEquipmentInSlot indices 4/3/2/1, `$id` and `#ore-dictionary` forms, `:default` fallback in
// AnimationManager#predicateArmor), so the old "not yet checked" marker is gone.
package com.fox.ysmu.client.animation.condition;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.item.ItemStack;
import net.minecraftforge.oredict.OreDictionary;

import com.fox.ysmu.compat.BackhandCompat;
import com.google.common.collect.Lists;
import com.google.common.collect.Maps;

public class ConditionArmor {

    private static final Pattern ID_PRE_REG = Pattern.compile("^(.+?)\\$(.*?)$");
    private static final Pattern TAG_PRE_REG = Pattern.compile("^(.+?)#(.*?)$");
    private static final String EMPTY = "";

    // ArmorControllerDiscovery.java:36-48 considers all equipment slots for explicit controllers and events.
    // 1.7.10 slot 0 is the main hand. The offhand key is internal and never sent to getEquipmentInSlot.
    public static final int MAIN_HAND = 0;
    public static final int OFF_HAND = 5;
    public static final List<Integer> EQUIPMENT_SLOTS = List.of(MAIN_HAND, OFF_HAND, 1, 2, 3, 4);

    public static ItemStack equippedItem(EntityPlayer player, int slotIndex) {
        return slotIndex == OFF_HAND ? BackhandCompat.getOffhandItem(player) : player.getEquipmentInSlot(slotIndex);
    }

    public static boolean handSlot(int index) {
        return index == MAIN_HAND || index == OFF_HAND;
    }

    public static String bodyControllerName(int index) {
        String slot = getSlotNameFromIndex(index);
        return handSlot(index) ? "player.armor_" + slot : slot + "_controller";
    }

    // 1.7.10: 使用 Integer 作为 Key 来代表装备槽位索引
    private final Map<Integer, Map<String, String>> idTest = Maps.newHashMap();
    private final Map<Integer, List<String>> oreDictTest = Maps.newHashMap();

    public void addTest(String name) {
        Matcher matcherId = ID_PRE_REG.matcher(name);
        if (matcherId.find()) {
            // 1.7.10: 将字符串槽位名转换为整数索引
            int slotIndex = getSlotIndexFromString(matcherId.group(1));
            if (slotIndex == -1) { // -1 表示无效槽位
                return;
            }
            String id = HandItemCondition.canonicalId(matcherId.group(2));
            if (!id.isEmpty()) idTest.computeIfAbsent(slotIndex, ignored -> new HashMap<>())
                .putIfAbsent(id, name);
            return;
        }

        Matcher matcherTag = TAG_PRE_REG.matcher(name);
        if (matcherTag.find()) {
            int slotIndex = getSlotIndexFromString(matcherTag.group(1));
            if (slotIndex == -1) {
                return;
            }
            String oreName = matcherTag.group(2);
            if (!oreName.isEmpty()) oreDictTest.computeIfAbsent(slotIndex, ignored -> Lists.newArrayList())
                .add(oreName);
        }
    }

    // 1.7.10: 方法签名改变，使用 EntityPlayer 和 int 索引
    public String doTest(EntityPlayer player, int slotIndex) {
        ItemStack item = equippedItem(player, slotIndex);
        if (item == null || item.getItem() == null || item.stackSize <= 0) return EMPTY;
        var ids = idTest.get(slotIndex);
        if (ids != null) {
            String match = ids.get(InnerClassify.registryId(item));
            if (match != null) return match;
        }
        var tags = oreDictTest.get(slotIndex);
        return tags == null ? EMPTY
            : HandItemCondition.firstOre(
                getSlotNameFromIndex(slotIndex) + "#",
                tags,
                OreDictionary.getOreIDs(item),
                OreDictionary::getOreName);
    }

    /** ConditionArmor.java:115-117. */
    public boolean hasTest(int slotIndex) {
        return oreDictTest.containsKey(slotIndex) || idTest.containsKey(slotIndex);
    }

    /** ConditionArmor.java:119-122 and EnumUtil.java:14-16,22-24 use the complete equipment vocabulary. */
    public static int getSlotIndexFromString(String type) {
        if ("mainhand".equals(type)) return MAIN_HAND;
        if ("offhand".equals(type)) return OFF_HAND;
        if ("head".equals(type)) {
            return 4;
        }
        if ("chest".equals(type)) {
            return 3;
        }
        if ("legs".equals(type)) {
            return 2;
        }
        if ("feet".equals(type)) {
            return 1;
        }
        return -1; // 表示无效或不支持的槽位
    }

    public static String getSlotNameFromIndex(int index) {
        switch (index) {
            case MAIN_HAND:
                return "mainhand";
            case OFF_HAND:
                return "offhand";
            case 1:
                return "feet";
            case 2:
                return "legs";
            case 3:
                return "chest";
            case 4:
                return "head";
            default:
                return "";
        }
    }
}
