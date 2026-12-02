package org.rlplayer.android;

import java.util.List;
import java.util.function.Supplier;

/** Exact published artist credits and independently sourced portraits. */
final class VerifiedArtistSources {
    private static final String GSO_PHOTO = "https://www.gso.org.cn/wp-content/uploads/2015/07/%E7%81%BF%E7%83%821-260x185.jpg";
    private static final String IWANAGA_PHOTO = "https://i-strings.net/wp-content/uploads/2020/09/IMG_0285-1-scaled-e1600851262223.jpg";
    private static final String PROMUSICA_PHOTO = "https://www.orquestapromusica.com/Documentos/Fotos/0/1/2/7/127_2.jpg";
    private static final String QUARTET_CONCERT = "https://www.philiahall.com/html/series/180319.php";
    private static final String QUARTET_PHOTO = "https://www.philiahall.com/html/series/"
            + "%E3%83%81%E3%82%A7%E3%82%B3%E3%83%BB%E3%83%95%E3%82%A3%E3%83%ABSQ%28200x200%29.jpg";
    private static final String SNOW_RELEASE = "https://touhou.arrangement-chronicle.com/circle/GET%20IN%20THE%20RING%C3%97TUMENECO/album/Another%20World2";

    private VerifiedArtistSources() { }

    static List<String> joinedCredit(String credit) {
        String value = MetadataProvider.normalize(credit).replaceAll("\\s*/\\s*", "/");
        return "yukina/get in the ring".equals(value) ? java.util.Arrays.asList("yukina", "GET IN THE RING")
                : java.util.Collections.emptyList();
    }

    static MetadataProvider.Hit profile(String artist, Supplier<String> anchor) {
        String identity = MetadataProvider.normalize(artist);
        return switch (identity) {
            case "岩永知樹", "岩永 知樹", "tomoki iwanaga", "iwanaga tomoki" ->
                    new MetadataProvider.Hit("i-strings",
                            "東京藝術大学卒業のチェロ奏者。ソロと室内楽、オーケストラへの客演、スタジオ録音や指導で活動している。",
                            "https://i-strings.net/%E8%AC%9B%E5%B8%AB/", IWANAGA_PHOTO);
            case "广州交响乐团“灿烂金属”铜管五重奏", "广州交响乐团\"灿烂金属\"铜管五重奏",
                 "广州交响乐团灿烂金属铜管五重奏", "灿烂金属铜管五重奏", "gso brass quintet" ->
                    new MetadataProvider.Hit("广州交响乐团",
                            "广州交响乐团旗下的铜管五重奏，2009 年组建。同年获第七届中国音乐金钟奖室内乐铜管五重奏项目金奖及中国作品演奏奖。",
                            "https://www.gso.org.cn/portfolio/artist-gso-brass-quintet/index.html", GSO_PHOTO);
            case "orquesta de cámara promúsica de málaga", "orquesta de camara promusica de malaga",
                 "orquesta de cámara promúsica" ->
                    new MetadataProvider.Hit("Asociación Promúsica de Málaga",
                            "Orquesta de cámara del Proyecto Promúsica de Málaga, activa desde 2009. Dirigida por Javier Claudio Portales, reúne a jóvenes intérpretes de Andalucía.",
                            "https://www.orquestapromusica.com/es/pagina/ver/1008-orquesta-de-camara-promusica.html", PROMUSICA_PHOTO);
            case "czech philharmonic string quartet" -> MetadataProvider.same(anchor.get(), "Csikos Post")
                    ? new MetadataProvider.Hit("Philia Hall",
                            "A Czech chamber ensemble founded in 1992. Philia Hall lists Milan Vavřínek and Josef Špaček in the quartet performing Csikos Post in 2018.",
                            QUARTET_CONCERT, QUARTET_PHOTO)
                    : new MetadataProvider.Hit("Czech Philharmonic",
                            "A Czech chamber ensemble. The Czech Philharmonic lists Milan Vavřínek and Josef Špaček among the quartet’s players, and notes its recordings and tours in Japan.",
                            "https://www.ceskafilharmonie.cz/en/players/milan-vavrinek/", "");
            case "游戏科学", "game science" -> MetadataProvider.same(anchor.get(), "不由己")
                    ? new MetadataProvider.Hit("Steam · Game Science",
                            "《黑神话：悟空》的开发和发行团队。官方游戏音乐精选集将游戏科学和 8082 Audio 并列署名，收录了《不由己》。",
                            "https://store.steampowered.com/app/3288260/Black_Myth_Wukong_Soundtrack_Selection/?l=schinese", "")
                    : null;
            case "yukina", "get in the ring" -> snowRemix(identity, anchor.get());
            default -> null;
        };
    }

    private static MetadataProvider.Hit snowRemix(String artist, String title) {
        String track = MetadataProvider.normalize(title).replaceAll("[^\\p{L}\\p{N}]", "");
        if (!"雪琥珀snowamberremix".equals(track)) return null;
        if ("yukina".equals(artist)) return new MetadataProvider.Hit("東方編曲録",
                "TUMENECO のボーカリスト。『Another World2』収録の「雪琥珀 -snow amber- Remix」では、みぃと共に歌唱。",
                SNOW_RELEASE, "");
        return new MetadataProvider.Hit("東方編曲録",
                "東方アレンジの音楽サークル。TUMENECO と共同で『Another World2』を発表し、「雪琥珀 -snow amber- Remix」を収録。",
                SNOW_RELEASE, "");
    }

    static boolean allowsImage(String url) {
        return GSO_PHOTO.equals(url) || IWANAGA_PHOTO.equals(url) || PROMUSICA_PHOTO.equals(url) || QUARTET_PHOTO.equals(url);
    }
}
