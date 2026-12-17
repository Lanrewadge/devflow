package com.devflow.provisioning;

import com.devflow.catalog.Catalog;
import com.devflow.common.ApiException;
import java.math.BigDecimal;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Kubernetes-style quantities ("500m", "1", "1.5" CPU; "512Mi", "2Gi" memory) parsed into whole units. */
public record ResourceSpec(int cpuMillicores, int memoryMib) {

    private static final Pattern CPU = Pattern.compile("^(\\d{1,5})m$|^(\\d{1,2}(?:\\.\\d{1,3})?)$");
    private static final Pattern MEMORY = Pattern.compile("^(\\d{1,6})(Mi|Gi)$");

    public static ResourceSpec parse(String cpu, String memory) {
        Matcher c = CPU.matcher(cpu == null ? "" : cpu.trim());
        if (!c.matches()) {
            throw ApiException.badRequest("resources.cpu must look like 500m, 1 or 1.5");
        }
        int millicores = c.group(1) != null ? Integer.parseInt(c.group(1))
                : new BigDecimal(c.group(2)).movePointRight(3).intValueExact();
        Matcher m = MEMORY.matcher(memory == null ? "" : memory.trim());
        if (!m.matches()) {
            throw ApiException.badRequest("resources.memory must look like 512Mi or 2Gi");
        }
        int mib = Integer.parseInt(m.group(1)) * (m.group(2).equals("Gi") ? 1024 : 1);
        Catalog.Limits limits = Catalog.LIMITS;
        if (millicores < limits.minCpuMillicores() || millicores > limits.maxCpuMillicores()) {
            throw ApiException.badRequest("resources.cpu must be between " + limits.minCpuMillicores() + "m and " + limits.maxCpuMillicores() + "m");
        }
        if (mib < limits.minMemoryMib() || mib > limits.maxMemoryMib()) {
            throw ApiException.badRequest("resources.memory must be between " + limits.minMemoryMib() + "Mi and " + limits.maxMemoryMib() + "Mi");
        }
        return new ResourceSpec(millicores, mib);
    }
}
