package com.sreleaf.agent.workflow;

import java.io.Serializable;

public record TraceStep(
        String node,
        String summary,
        long elapsedMs
) implements Serializable {
}
