package dev.aof.questqueen.data;

import com.mojang.serialization.Codec;
import com.mojang.serialization.codecs.RecordCodecBuilder;

import java.util.List;

/**
 * A pack's own words for the pop-up that opens when a finished quest leads to a fork (two or more XOR arrows).
 * Every field is optional: what a pack leaves out keeps the book's own words.
 */
public record ForkText(String title, String subtitle, List<String> body, String button, String tag) {
    public static final ForkText DEFAULT = new ForkText(
            "CONGRATULATIONS",
            "YOU TOTALLY SMASHED THAT QUEST (YAY)",
            List.of("NOW IT'S TIME TO MAKE AN IMPORTANT DECISION",
                    "THERE IS A FORK IN THE QUESTLINE, YOU MAY ONLY CHOOSE ONE DIRECTION (THE OTHER WILL BE LOCKED)"),
            "UNDERSTOOD",
            "XOR QUEST COMPLETE");

    public static final Codec<ForkText> CODEC = RecordCodecBuilder.create(instance -> instance.group(
            Codec.STRING.optionalFieldOf("title", DEFAULT.title()).forGetter(ForkText::title),
            Codec.STRING.optionalFieldOf("subtitle", DEFAULT.subtitle()).forGetter(ForkText::subtitle),
            Codec.STRING.listOf().optionalFieldOf("body", DEFAULT.body()).forGetter(ForkText::body),
            Codec.STRING.optionalFieldOf("button", DEFAULT.button()).forGetter(ForkText::button),
            Codec.STRING.optionalFieldOf("tag", DEFAULT.tag()).forGetter(ForkText::tag)
    ).apply(instance, ForkText::new));

    public ForkText {
        body = List.copyOf(body);
    }
}
