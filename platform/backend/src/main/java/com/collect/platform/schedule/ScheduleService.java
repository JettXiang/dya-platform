package com.collect.platform.schedule;

import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

@Service
public class ScheduleService {

    private final ScheduleRepository repo;

    public ScheduleService(ScheduleRepository repo) {
        this.repo = repo;
    }

    public List<Map<String, Object>> list(String date) {
        return repo.listByDate(LocalDate.parse(date));
    }

    public void upsert(Map<String, Object> body) {
        String date = String.valueOf(body.get("date"));
        String accountCode = String.valueOf(body.get("accountCode"));
        Object rawStatus = body.get("status");
        String status = rawStatus == null || String.valueOf(rawStatus).isBlank()
                ? null : String.valueOf(rawStatus).trim();
        if (status != null && !"work".equals(status) && !"leave".equals(status) && !"vacation".equals(status)) {
            throw new IllegalArgumentException("排班状态只能是 work / leave / vacation");
        }
        Long accountId = repo.findAccountId(accountCode);
        if (accountId == null) {
            throw new IllegalArgumentException("账号不存在：" + accountCode);
        }
        LocalDate day;
        try {
            day = LocalDate.parse(date);
        } catch (java.time.format.DateTimeParseException ex) {
            throw new IllegalArgumentException("日期格式应为 yyyy-MM-dd");
        }
        repo.upsert(accountId, day, status, body.get("note"));
    }
}
