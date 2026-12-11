package com.ysj.photorecall.service;

import com.ysj.photorecall.dao.PhotoDao;
import com.ysj.photorecall.dto.ImportDtos;
import com.ysj.photorecall.web.dto.ImportCheckReq;
import java.util.ArrayList;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/**
 * 导入判定：<b>先判定、后上传</b>。
 *
 * <p>这个顺序是本项目流量的主要节省点 —— 命中的照片一个字节都不上传。</p>
 */
@Service
@RequiredArgsConstructor
public class ImportService {

    private final PhotoDao photoDao;
    private final DedupeService dedupeService;

    public ImportDtos.CheckResp check(long userId, ImportCheckReq req) {
        List<ImportDtos.CheckResult> results = new ArrayList<>(req.items().size());
        int news = 0;
        int dups = 0;

        for (int i = 0; i < req.items().size(); i++) {
            ImportCheckReq.ImportItem item = req.items().get(i);
            String hash = item.fileHash();

            if (hash != null && photoDao.existsByHash(userId, hash)) {
                results.add(new ImportDtos.CheckResult(i, "DUP_EXACT", null));
                dups++;
                continue;
            }

            Long similar = dedupeService.findSimilar(userId, item.pHash());
            if (similar != null) {
                results.add(new ImportDtos.CheckResult(i, "DUP_SIMILAR", similar));
                dups++;
                continue;
            }

            results.add(new ImportDtos.CheckResult(i, "NEW", null));
            news++;
        }

        return new ImportDtos.CheckResp(req.items().size(), news, dups, results);
    }
}
