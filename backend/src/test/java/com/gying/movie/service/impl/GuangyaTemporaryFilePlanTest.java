package com.gying.movie.service.impl;

import static org.junit.jupiter.api.Assertions.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gying.movie.config.GuangyaProperties;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class GuangyaTemporaryFilePlanTest {
    final ObjectMapper json=new ObjectMapper(); final GuangyaProperties properties=new GuangyaProperties();
    final GuangyaTemporaryFilePlan plans=new GuangyaTemporaryFilePlan(properties,json);
    JsonNode dir(String id,String parent,String name){return json.createObjectNode().put("fileId",id).put("parentId",parent).put("fileName",name).put("resType",2).put("dirType",1);}
    JsonNode file(String id,String parent,String name,long bytes){return json.createObjectNode().put("fileId",id).put("parentId",parent).put("fileName",name).put("resType",1).put("dirType",1).put("fileSize",bytes);}
    @Test void preservesWholeCollectionWithVideoAndSupWithoutIsDirOrDirectorySize(){
        var tree=Map.of("",List.of(dir("d","owner-root","合集")),"d",List.of(file("v","d","Film.mkv",20_765_217_539L),file("s","d","Film.sup",58_928_453)));
        var plan=plans.source(parent->tree.getOrDefault(parent,List.of()));
        assertEquals(List.of("d"),plan.roots());assertEquals(3,plan.expected().size());
        assertEquals(20_765_217_539L,plan.expected().stream().filter(f->f.path().endsWith("mkv")).findFirst().orElseThrow().size());
    }
    @Test void normalFilesWithDirTypeOneAreNotRecursivelyBrowsed(){
        var plan=plans.source(parent->{assertEquals("",parent);return List.of(file("v","","Film.mkv",10));});
        assertEquals(List.of("v"),plan.roots());assertEquals(1,plan.expected().size());
    }
    @Test void mixedFolderPromotesOnlySafeVideoAndSubtitleLeaves(){
        var tree=Map.of("",List.of(dir("d","","合集")),"d",List.of(file("v","d","Film.mkv",10),file("s","d","Film.sup",2),file("ad","d","打开广告.exe",9)));
        var plan=plans.source(parent->tree.getOrDefault(parent,List.of()));assertEquals(java.util.Set.of("v","s"),java.util.Set.copyOf(plan.roots()));
        assertEquals(List.of("Film.mkv","Film.sup"),plan.expected().stream().map(f->f.path()).toList());
    }
    @Test void sensitiveFolderIsNeverReadOrIncluded(){
        var plan=plans.source(parent->{assertEquals("",parent);return List.of(dir("x","","NSFW"),file("v","","Film.mkv",10));});
        assertEquals(List.of("v"),plan.roots());
    }
    @Test void flattenedDuplicateNamesAreRejectedInsteadOfOverwriting(){
        var tree=Map.of("",List.of(dir("a","","A"),dir("b","","B")),"a",List.of(file("va","a","Film.mkv",10),file("ea","a","ad.exe",1)),"b",List.of(file("vb","b","Film.mkv",10),file("eb","b","ad.exe",1)));
        assertThrows(IllegalStateException.class,()->plans.source(parent->tree.getOrDefault(parent,List.of())));
    }
    @Test void repeatedFileIdsAndCyclesAreRejected(){
        assertThrows(IllegalStateException.class,()->plans.source(parent->List.of(dir("same",parent,"Folder"))));
    }
    @Test void dirTypeDoesNotSubstituteForMissingResType(){
        var node=json.createObjectNode().put("fileId","v").put("fileName","Film.mkv").put("fileSize",10).put("dirType",1);
        assertThrows(IllegalStateException.class,()->plans.source(parent->List.of(node)));
    }
    @Test void booleanSizeAndMismatchedNestedParentAreRejected(){
        var booleanSize=json.createObjectNode().put("fileId","v").put("fileName","Film.mkv").put("resType",1).put("fileSize",true);
        assertThrows(IllegalStateException.class,()->plans.source(parent->List.of(booleanSize)));
        var tree=Map.of("",List.of(dir("d","","Folder")),"d",List.of(file("v","other","Film.mkv",10)));
        assertThrows(IllegalStateException.class,()->plans.source(parent->tree.getOrDefault(parent,List.of())));
    }
    @Test void subtitleOnlyIsNotAConfirmedFilmResource(){assertThrows(IllegalStateException.class,()->plans.source(parent->List.of(file("s","","Film.sup",2))));}
    @Test void exactDestinationAndSafeSubsetHaveDifferentAcceptance(){
        var plan=plans.source(parent->List.of(file("v","","Film.mkv",10),file("s","","Film.sup",2)));
        assertFalse(plans.matches(parent->List.of(file("own-v","target","Film.mkv",10)),"target",plan.expected(),false));
        assertTrue(plans.matches(parent->List.of(file("own-v","target","Film.mkv",10)),"target",plan.expected(),true));
        assertFalse(plans.matches(parent->List.of(file("own-v","target","Film.mkv",11)),"target",plan.expected(),true));
        assertFalse(plans.matches(parent->List.of(file("other","target","Unrelated.mkv",10)),"target",plan.expected(),true));
    }
    @Test void changedSensitiveDestinationCannotBeDeleted(){
        var plan=plans.source(parent->List.of(file("v","","Film.mkv",10)));
        assertThrows(IllegalStateException.class,()->plans.matches(parent->List.of(file("ad","target","NSFW.mkv",10)),"target",plan.expected(),true));
    }
    @Test void directoryAndEntryBoundsAreEnforced(){
        properties.setMaxEntries(1);assertThrows(IllegalStateException.class,()->plans.source(parent->List.of(file("v","","A.mkv",10),file("s","","A.sup",2))));
    }
}
