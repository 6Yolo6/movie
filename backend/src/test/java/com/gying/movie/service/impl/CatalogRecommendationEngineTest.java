package com.gying.movie.service.impl;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static com.gying.movie.service.impl.CatalogRecommendationEngine.*;

class CatalogRecommendationEngineTest {
    private Film film(String id,String series,List<String> genres,double rating) {
        return new Film(id,id,null,2020,"mv",null,series,genres,List.of(),List.of(),rating,10,1);
    }
    @Test void personalContentOutranksPopularUnrelatedFilmAndExcludesSeen() {
        Film seed=film("seed",null,List.of("科幻"),8), related=film("related",null,List.of("科幻"),7), unrelated=film("unrelated",null,List.of("爱情"),10);
        var result=recommend(List.of(seed,unrelated,related),Map.of("seed",3D),Set.of("seed"),List.of(),Constraints.none(),10);
        assertEquals(List.of("related","unrelated"),result.stream().map(r->r.movie().id()).toList());
        assertTrue(result.get(0).reasons().get(0).contains("seed"));
    }
    @Test void sparseCollaborativeSignalsRequireTwoIndependentCoFavorites() {
        Film seed=film("seed",null,List.of("科幻"),8), other=film("other",null,List.of("爱情"),7);
        var one=List.of(new Interaction("1","seed"),new Interaction("1","other"));
        var two=new ArrayList<>(one);two.add(new Interaction("2","seed"));two.add(new Interaction("2","other"));
        var a=recommend(List.of(seed,other),Map.of("seed",3D),Set.of("seed"),one,Constraints.none(),2).get(0);
        var b=recommend(List.of(seed,other),Map.of("seed",3D),Set.of("seed"),two,Constraints.none(),2).get(0);
        assertEquals(0D,a.signals().get("collaborative"));assertTrue(b.signals().get("collaborative")>0);
        assertTrue(b.reasons().stream().anyMatch(r->r.contains("多位")));
    }
    @Test void diversityPromotesDifferentSeriesWithComparableScores() {
        var result=recommend(List.of(film("a","series",List.of("科幻"),9),film("b","series",List.of("科幻"),8.9),film("c","other",List.of("爱情"),8.8)),Map.of(),Set.of(),List.of(),Constraints.none(),3);
        assertEquals(List.of("a","c","b"),result.stream().map(r->r.movie().id()).toList());
    }
    @Test void constraintsAreConjunctiveAndMissingProfileUsesColdStart() {
        var result=recommend(List.of(film("a",null,List.of("科幻","动作"),9),film("b",null,List.of("科幻"),10),film("c",null,List.of("科幻","动作"),7)),Map.of("missing",3D),Set.of(),List.of(),new Constraints(Set.of("科幻","动作"),"mv",2020,8),10);
        assertEquals(1,result.size());assertEquals("a",result.get(0).movie().id());
        assertEquals(0D,result.get(0).signals().get("content"));
    }
    @Test void rankingIsDeterministicAndDoesNotMutateInput() {
        var input=List.of(film("b",null,List.of("剧情"),8),film("a",null,List.of("剧情"),8));
        assertEquals(recommend(input,Map.of(),Set.of(),List.of(),Constraints.none(),2),recommend(input,Map.of(),Set.of(),List.of(),Constraints.none(),2));
        assertEquals("b",input.get(0).id());
    }

    @Test void reusableFeaturesAreUserSpecificAndContainNoIdentifiers() {
        var index=new FeatureIndex(List.of(film("science",null,List.of("科幻"),8),film("romance",null,List.of("爱情"),8)));
        var a=index.features(Map.of("science",3D));var b=index.features(Map.of("romance",3D));
        assertTrue(a.vector().containsKey("genre:科幻"));assertFalse(a.vector().containsKey("science"));
        assertFalse(a.vector().containsKey("genre:爱情"));assertTrue(b.vector().containsKey("genre:爱情"));
        assertFalse(index.features(Map.of("missing",3D,"science",Double.NaN)).personalized());
        assertThrows(UnsupportedOperationException.class,()->a.vector().put("x",1D));
    }
    @Test void duplicateNeighborEventsDoNotInflateIndependentSupport() {
        var input=List.of(film("seed",null,List.of("科幻"),8),film("other",null,List.of("爱情"),8));
        var interactions=List.of(new Interaction("1","seed"),new Interaction("1","other"),new Interaction("1","seed"),new Interaction("1","other"));
        assertEquals(0,recommend(input,Map.of("seed",3D),Set.of("seed"),interactions,Constraints.none(),2).get(0).signals().get("collaborative"));
    }
    @Test void durationAndExcludedGenresApplyBeforeRanking() {
        Film valid=new Film("valid","短科幻",null,2024,"mv",null,null,List.of("科幻"),List.of(),List.of(),8,10,1,"","",List.of(),List.of(),100);
        Film missing=film("missing",null,List.of("科幻"),10), horror=film("horror",null,List.of("科幻","恐怖"),10);
        var c=NaturalMovieQuery.parse("近几年科幻电影，不要恐怖，不超过两小时").constraints();
        assertEquals(List.of("valid"),recommend(List.of(valid,missing,horror),Map.of(),Set.of(),List.of(),c,12).stream().map(r->r.movie().id()).toList());
    }

    @Test void recommendRelatedMatchesFullRecommendAcrossRichFixtures() {
        Film seed = new Film("seed", "星际探索", null, 2021, "mv", null, "星际",
                List.of("科幻", "冒险"), List.of("诺兰"), List.of("马修", "安妮"),
                8.6, 50, 1, "", "", List.of("美国"), List.of("英语"), 150);
        List<Film> candidates = List.of(
                seed,
                new Film("c1", "星际穿越", null, 2014, "mv", null, "星际",
                        List.of("科幻", "冒险"), List.of("诺兰"), List.of("马修", "安妮"),
                        9.3, 80, 1, "", "", List.of("美国"), List.of("英语"), 169),
                new Film("c2", "火星救援", null, 2015, "mv", null, "太空",
                        List.of("科幻", "冒险"), List.of("雷德利"), List.of("马特"),
                        8.5, 65, 1, "", "", List.of("美国"), List.of("英语"), 144),
                new Film("c3", "盗梦空间", null, 2010, "mv", null, "梦境",
                        List.of("科幻", "悬疑"), List.of("诺兰"), List.of("莱昂纳多"),
                        9.4, 90, 1, "", "", List.of("美国"), List.of("英语"), 148),
                new Film("c4", "星际迷航", null, 2020, "mv", null, "星际",
                        List.of("科幻", "动作"), List.of("艾布拉姆斯"), List.of("克里斯"),
                        8.0, 45, 1, "", "", List.of("美国"), List.of("英语"), 127),
                new Film("c5", "流浪地球", null, 2023, "mv", null, "流浪",
                        List.of("科幻", "冒险"), List.of("郭帆"), List.of("吴京"),
                        8.3, 70, 1, "", "", List.of("中国大陆"), List.of("汉语普通话"), 173),
                new Film("c6", "同分甲", null, 2021, "mv", null, null,
                        List.of("科幻"), List.of("导演甲"), List.of("安妮"),
                        8.0, 40, 0, "", "", List.of("美国"), List.of("英语"), 120),
                new Film("c7", "同分乙", null, 2021, "mv", null, null,
                        List.of("科幻"), List.of("导演乙"), List.of("安妮"),
                        8.0, 40, 0, "", "", List.of("美国"), List.of("英语"), 120),
                new Film("c8", "浪漫假日", null, 2022, "mv", null, null,
                        List.of("爱情", "喜剧"), List.of("导演丙"), List.of("演员丙"),
                        9.0, 85, 1, "", "", List.of("法国"), List.of("法语"), 110)
        );
        FilmSets[] sets = candidates.stream().map(FilmSets::of).toArray(FilmSets[]::new);
        List<Film> prefiltered = new ArrayList<>();
        prefiltered.add(seed);
        for (Film candidate : candidates) {
            if (!candidate.id().equals(seed.id())
                    && (similarity(seed, candidate) > .10 || Objects.equals(seed.seriesName(), candidate.seriesName()))) {
                prefiltered.add(candidate);
            }
        }
        List<String> expected = recommend(prefiltered, Map.of(seed.id(), 3D), Set.of(seed.id()),
                List.of(), Constraints.none(), 8).stream().map(r -> r.movie().id()).toList();
        List<String> fastWithSets = recommendRelated(seed, candidates, sets, 8).stream().map(Film::id).toList();
        List<String> fastWithoutSets = recommendRelated(seed, candidates, null, 8).stream().map(Film::id).toList();
        assertEquals(expected, fastWithSets);
        assertEquals(expected, fastWithoutSets);
        assertFalse(fastWithSets.contains("c8"));
        assertEquals(fastWithSets, recommendRelated(seed, candidates, sets, 8).stream().map(Film::id).toList());
    }

    @Test void denseFeatureIndexPreservesExactLexicographicalDotProductAndHandlesUnknownKeys() {
        Film seed1 = new Film("s1", "星际穿越", "Interstellar", 2014, "mv", null, "星际",
                List.of("科幻", "冒险", "剧情"), List.of("诺兰"), List.of("马修", "安妮"),
                9.3, 80, 1, "", "", List.of("美国"), List.of("英语"), 169);
        Film seed2 = new Film("s2", "盗梦空间", "Inception", 2010, "mv", null, "梦境",
                List.of("科幻", "悬疑"), List.of("诺兰"), List.of("莱昂纳多"),
                9.4, 90, 1, "", "", List.of("美国", "英国"), List.of("英语"), 148);
        Film cand1 = new Film("c1", "火星救援", "The Martian", 2015, "mv", null, null,
                List.of("科幻", "冒险"), List.of("雷德利"), List.of("马特"),
                8.5, 65, 1, "", "", List.of("美国"), List.of("英语"), 144);
        Film cand2 = new Film("c2", "蝙蝠侠", "Batman", 2012, "mv", null, null,
                List.of("动作", "剧情"), List.of("诺兰"), List.of("安妮"),
                8.8, 75, 1, "", "", List.of("美国", "英国"), List.of("英语"), 164);
        Film cand3 = new Film("c3", "浪漫假日", "Holiday", 2022, "mv", null, null,
                List.of("爱情", "喜剧"), List.of("其他导演"), List.of("其他演员"),
                8.0, 50, 1, "", "", List.of("法国"), List.of("法语"), 110);

        List<Film> catalog = List.of(seed1, seed2, cand1, cand2, cand3);
        FeatureIndex index = new FeatureIndex(catalog);
        UserFeatures user = index.features(Map.of("s1", 3D, "s2", 1D));
        List<Ranked> ranked = index.recommend(user, Set.of("s1", "s2"), List.of(), Constraints.none(), 10);
        assertEquals(3, ranked.size());

        for (Ranked item : ranked) {
            Map<String, Double> filmVector = index.features(Map.of(item.movie().id(), 1D)).vector();
            double expectedContent = 0;
            for (Map.Entry<String, Double> entry : filmVector.entrySet()) {
                Double userWeight = user.vector().get(entry.getKey());
                if (userWeight != null) {
                    expectedContent += entry.getValue() * userWeight;
                }
            }
            assertEquals(expectedContent, item.signals().get("content"), 0D, item.movie().id());
        }
        assertEquals("c3", ranked.get(2).movie().id());

        UserFeatures unknownOnly = new UserFeatures(Map.of("genre:不存在", 1.0), Map.of("s1", 1.0), Map.of());
        List<Ranked> fallback = index.recommend(unknownOnly, Set.of("s1"), List.of(), Constraints.none(), 5);
        assertEquals(4, fallback.size());
        for (Ranked item : fallback) {
            assertEquals(0D, item.signals().get("content"), 0D);
        }
    }
}
