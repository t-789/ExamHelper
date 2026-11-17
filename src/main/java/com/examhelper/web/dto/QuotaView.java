package com.examhelper.web.dto;

import com.examhelper.model.Models.ServerDailyQuota;
import com.examhelper.model.Models.UserDailyQuota;

public record QuotaView(UserDailyQuota user, ServerDailyQuota server) {
}