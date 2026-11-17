package com.examhelper.practice;

import com.examhelper.model.DomainEnums.PracticeMode;
import com.examhelper.model.Models.PracticeRequirement;
import com.examhelper.model.Models.WriterPractice;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.springframework.stereotype.Service;

@Service
public class CrossChapterReuseService {

    private final PracticeRepository repository;

    public CrossChapterReuseService(PracticeRepository repository) {
        this.repository = repository;
    }

    public List<PracticeRepository.BatchItem> supplement(String taskId, String chapter,
                                                          PracticeRequirement requirement,
                                                          int currentCount) {
        if (requirement == null || requirement.mode() == PracticeMode.NONE
                || requirement.minimum() <= 0 || currentCount >= requirement.minimum()) {
            return List.of();
        }
        int need = (int) Math.max(0, requirement.minimum() - currentCount);
        List<PracticeRepository.Delivered> delivered = repository.listPractices(taskId);
        List<PracticeRepository.BatchItem> result = new ArrayList<>();
        Set<String> families = new LinkedHashSet<>();
        for (PracticeRepository.Delivered item : delivered) {
            if (result.size() >= need) {
                break;
            }
            if (item.practice().sourceKind() != com.examhelper.model.DomainEnums.PracticeSourceKind.BANK
                    || item.chapterKey().equals(chapter)
                    || item.familyId() == null
                    || !families.add(item.familyId())) {
                continue;
            }
            WriterPractice practice = item.practice();
            result.add(new PracticeRepository.BatchItem(practice, item.familyId(),
                    repository.targets(item.practiceId()), true, item.practiceId(),
                    item.chapterKey()));
        }
        return result;
    }
}