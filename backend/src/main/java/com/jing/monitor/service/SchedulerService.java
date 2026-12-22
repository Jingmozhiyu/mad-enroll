package com.jing.monitor.service;

import com.jing.monitor.core.CourseCrawler;
import com.jing.monitor.model.AlertType;
import com.jing.monitor.model.Course;
import com.jing.monitor.model.CourseSection;
import com.jing.monitor.model.SectionInfo;
import com.jing.monitor.model.StatusMapping;
import com.jing.monitor.model.UserSectionSubscription;
import com.jing.monitor.model.dto.SchedulerStatusRespDto;
import com.jing.monitor.repository.CourseRepository;
import com.jing.monitor.repository.CourseSectionRepository;
import com.jing.monitor.repository.UserSectionSubscriptionRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

/**
 * Service responsible for polling synced courses and dispatching notifications
 * for subscribed sections.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class SchedulerService {

    private static final int CLOSED_INTERVAL_SECONDS = 5;
    private static final int ONE_SEAT_BASE_INTERVAL_SECONDS = 5;
    private static final int ONE_SEAT_LINEAR_STEP_SECONDS = 5;
    private static final int ONE_SEAT_WAITLIST_MAX_INTERVAL_SECONDS = 60;
    private static final int ONE_SEAT_OPEN_MAX_INTERVAL_SECONDS = 30;
    private static final int MULTI_SEAT_BASE_INTERVAL_SECONDS = 20;
    private static final int MULTI_SEAT_WAITLIST_MAX_INTERVAL_SECONDS = 160;
    private static final int MULTI_SEAT_OPEN_MAX_INTERVAL_SECONDS = 320;
    private static final int FETCH_FAILURE_RETRY_SECONDS = 10;
    private static final ZoneId MADISON_ZONE = ZoneId.of("America/Chicago");
    private static final String ALERT_CRAWLER_FAILURES = "crawler-failures";
    private static final String ALERT_SCHEDULER_STALLED = "scheduler-stalled";
    static final long FETCH_METRICS_WINDOW_MS = 10 * 60 * 1000L;
    // A longer gap means the course was not being monitored in between (disabled, then re-enabled),
    // not that it waited; the longest planned cooldown is a few minutes.
    static final long MAX_REVISIT_SAMPLE_MS = 60 * 60 * 1000L;

    private final CourseCrawler crawler;
    private final AlertPublisherService alertPublisherService;
    private final CourseRepository courseRepository;
    private final CourseSectionRepository courseSectionRepository;
    private final UserSectionSubscriptionRepository subscriptionRepository;
    private final OpsAlertService opsAlertService;

    private final Queue<QueuedCourse> dueCourseQueue = new ArrayDeque<>();
    private final Set<String> reportedVanishedDocIds = ConcurrentHashMap.newKeySet();
    private final AtomicInteger consecutiveFetchFailures = new AtomicInteger();
    private final LocalDateTime serviceStartedAt = LocalDateTime.now();
    private final Set<String> queuedCourseIds = new HashSet<>();
    private final Deque<FetchSample> recentFetches = new ArrayDeque<>();
    private final Map<String, Long> lastFetchStartedAtByCourse = new HashMap<>();
    private final long serviceStartedAtMillis = System.currentTimeMillis();
    private volatile LocalDateTime lastHeartbeatAt;
    private volatile LocalDateTime lastFetchStartedAt;
    private volatile LocalDateTime lastFetchFinishedAt;
    private volatile String lastFetchedCourseId;
    private volatile long lastFetchStartedAtMillis;
    private volatile long currentFetchIntervalMs;

    @Value("${monitor.scheduler-heartbeat-ms:1000}")
    private long heartbeatIntervalMs;

    @Value("${monitor.scheduler-fetch-interval-high-ms:1000}")
    private long fetchIntervalHighMs;

    @Value("${monitor.scheduler-fetch-interval-mid-ms:2000}")
    private long fetchIntervalMidMs;

    @Value("${monitor.scheduler-fetch-interval-low-ms:5000}")
    private long fetchIntervalLowMs;

    @Value("${monitor.scheduler-slow-task-warn-ms:20000}")
    private long slowTaskWarnMs;

    @Value("${monitor.alert.crawler-failure-threshold:20}")
    private int crawlerFailureThreshold;

    @Value("${monitor.alert.stall-minutes:2}")
    private long stallMinutes;

    enum AlertAction { NONE, SEND_OPEN_EMAIL, SEND_WAITLIST_EMAIL }

    /**
     * Heartbeat scheduler that discovers due courses and enqueues them for the crawler
     * worker. The heartbeat itself never calls the crawler directly.
     */
    @Scheduled(fixedDelayString = "${monitor.scheduler-heartbeat-ms:1000}")
    public synchronized void monitorTask() {
        LocalDateTime now = LocalDateTime.now();
        lastHeartbeatAt = now;
        refreshCurrentFetchIntervalMs();

        long startedAtMillis = System.currentTimeMillis();
        try {
            List<Course> dueCourses = courseRepository.findAllDueForPolling(now);
            if (dueCourses.isEmpty()) {
                return;
            }

            int enqueuedCount = 0;
            for (Course course : dueCourses) {
                if (enqueueCourseIfAbsent(course.getId(), course.getCourseId(), course.getTermCode(), course.getSubjectId())) {
                    enqueuedCount++;
                }
            }

            if (enqueuedCount > 0) {
                log.info("[Scheduler] Heartbeat enqueued {} due courses (queueSize={}).", enqueuedCount, dueCourseQueue.size());
            }
        } catch (Exception e) {
            log.error("[Scheduler] Heartbeat failed while discovering due courses.", e);
        } finally {
            logSlowTask("heartbeat", startedAtMillis, null);
        }
    }

    /**
     * Crawler worker that consumes queued courses at the current global interval, measured from the
     * start of the previous fetch so the request time does not stretch the cadence. It stays
     * single-threaded: a course is never fetched twice at once, which transition detection relies on.
     */
    @Scheduled(fixedDelayString = "${monitor.scheduler-fetch-tick-ms:1000}")
    public void consumeDueCourseQueue() {
        long nowMillis = System.currentTimeMillis();
        long intervalMs = currentFetchIntervalMs > 0 ? currentFetchIntervalMs : refreshCurrentFetchIntervalMs();
        if (lastFetchStartedAtMillis > 0 && nowMillis - lastFetchStartedAtMillis < intervalMs) {
            return;
        }

        QueuedCourse q = pollNextCourseId();
        if (q == null) {
            return;
        }
        String courseId = q.courseId();
        String subjectId = q.subjectId();
        String termCode = q.termCode();
        LocalDateTime startedAt = LocalDateTime.now();
        lastFetchStartedAt = startedAt;
        lastFetchedCourseId = courseKey(termCode, subjectId, courseId);
        long startedAtMillis = System.currentTimeMillis();
        lastFetchStartedAtMillis = startedAtMillis;

        try {
            List<UserSectionSubscription> subs = subscriptionRepository.findAllEnabledForActiveCourse(q.courseUuid());
            if (subs.isEmpty()) {
                log.info("[Scheduler] Dropping queued course {}:{} because it has no enabled subscriptions in an active term.", termCode, courseId);
                return;
            }

            recordFetch(courseKey(termCode, subjectId, courseId), q.enqueuedAtMillis(), startedAtMillis);
            processSingleCourse(termCode, subjectId, courseId, subs, startedAt);
        } catch (Exception e) {
            scheduleAfterFailureSafely(resolveCourseById(q.courseUuid()), startedAt, courseKey(termCode, subjectId, courseId));
            log.error("[Scheduler] Unhandled error while consuming queued course {}:{}", termCode, courseId, e);
            recordFetchFailure(courseKey(termCode, subjectId, courseId));
        } finally {
            lastFetchFinishedAt = LocalDateTime.now();
            logSlowTask("fetch", startedAtMillis, courseKey(termCode, subjectId, courseId));
        }
    }

    /**
     * Fetches one course snapshot, syncs the latest section state, and dispatches
     * notifications only for sections whose status transitioned in this poll.
     *
     * @param courseId UW 6-digit course id
     * @param subs enabled subscriptions that belong to this course
     * @param polledAt current heartbeat timestamp shared by this course poll
     */
    private void processSingleCourse(String termCode, String subjectId, String courseId, List<UserSectionSubscription> subs, LocalDateTime polledAt) {
        Course course = resolveCourse(subs);
        if (course == null) {
            log.warn("[Scheduler] Skipping course {} because no canonical course row could be resolved.", courseId);
            return;
        }

        try {
            List<SectionInfo> infos = crawler.fetchCourseStatus(termCode, subjectId, courseId);
            if (infos == null || infos.isEmpty()) {
                log.warn("[Scheduler] Fetch failed or returned empty data for course {}", courseId);
                scheduleAfterFailure(course, polledAt);
                recordFetchFailure(courseKey(termCode, subjectId, courseId));
                return;
            }
            if (infos.stream().anyMatch(info -> !termCode.equals(info.getTermCode())
                || !subjectId.equals(info.getSubjectId()) || !courseId.equals(info.getCourseId()))) {
                throw new IllegalArgumentException("Crawler returned a different term or course.");
            }

            // Keep the shared course row current before touching section snapshots.
            course = upsertCourse(course, infos.get(0));

            // existingSectionsByDocId: section doc id -> previously persisted section snapshot.
            // Sections are matched by doc id only: one class number (e.g. a lab) can belong to several packages.
            Map<String, CourseSection> existingSectionsByDocId =
                    courseSectionRepository.findAllByCourse_Id(course.getId()).stream()
                            .filter(section -> section.getDocId() != null && !section.getDocId().isBlank())
                            .collect(Collectors.toMap(CourseSection::getDocId, section -> section, (left, right) -> left, HashMap::new));

            // subsByDocId: section doc id -> enabled subs targeting that section.
            Map<String, List<UserSectionSubscription>> subsByDocId =
                    subs.stream().collect(Collectors.groupingBy(sub -> sub.getSection().getDocId(), HashMap::new, Collectors.toList()));
            reportVanishedSubscribedSections(courseKey(termCode, subjectId, courseId), infos, subsByDocId);

            // relevantStateChanged: whether any enabled section changed in status/openSeats/waitlistSeats this round.
            boolean relevantStateChanged = false;

            // Apply each fresh crawler snapshot and fan out alerts only on state transitions.
            for (SectionInfo info : infos) {
                String docId = info.getDocId();
                String sectionId = info.getSectionId();
                StatusMapping currentStatus = info.getStatus();
                CourseSection section = existingSectionsByDocId.get(docId);
                StatusMapping previousStatus = section == null ? null : section.getLastStatus();
                Integer previousOpenSeats = section == null ? null : section.getOpenSeats();
                Integer previousWaitlistSeats = section == null ? null : section.getWaitlistSeats();

                if (section == null) {
                    section = new CourseSection();
                    section.setDocId(docId);
                    section.setSectionId(sectionId);
                    log.info("[Scheduler] New section found {} (docId={}). Adding to DB.", sectionId, docId);
                }

                section.setCourse(course);
                section.setLastStatus(currentStatus);
                section.setOpenSeats(info.getOpenSeats());
                section.setCapacity(info.getCapacity());
                section.setWaitlistSeats(info.getWaitlistSeats());
                section.setWaitlistCapacity(info.getWaitlistCapacity());
                section.setOnlineOnly(info.isOnlineOnly());
                section.setMeetingInfo(info.getMeetingInfo());
                CourseSection savedSection = courseSectionRepository.save(section);
                existingSectionsByDocId.put(savedSection.getDocId(), savedSection);

                if (subsByDocId.containsKey(docId)
                        && hasRelevantSeatOrStatusChange(previousStatus, previousOpenSeats, previousWaitlistSeats, info)) {
                    relevantStateChanged = true;
                }

                if (previousStatus != currentStatus) {
                    if (previousStatus != null) {
                        log.info("[Scheduler] State changed: {} -> {} for {}", previousStatus, currentStatus, sectionId);
                    }
                    AlertAction action = determineAction(previousStatus, currentStatus);
                    for (UserSectionSubscription sub : subsByDocId.getOrDefault(docId, List.of())) {
                        String recipientEmail = sub.getUser().getEmail();
                        if (recipientEmail == null || recipientEmail.isBlank()) {
                            log.warn("[Scheduler] Skipping sub {} because email is missing.", sub.getId());
                            continue;
                        }
                        dispatchMail(action, recipientEmail, info, sub.getId());
                    }
                }
            }

            updateNextPoll(course, infos, subsByDocId, relevantStateChanged, polledAt);
            recordFetchSuccess();
        } catch (Exception e) {
            scheduleAfterFailure(course, polledAt);
            log.error("[Scheduler] Error processing course {}", courseId, e);
            recordFetchFailure(courseKey(termCode, subjectId, courseId));
        }
    }

    /**
     * Watchdog on its own scheduler thread: alerts when polling has stopped for {@code stallMinutes}
     * while there is work to do, and pushes a recovery notice once it runs again.
     */
    @Scheduled(fixedDelayString = "${monitor.alert.watchdog-ms:30000}", initialDelayString = "${monitor.alert.watchdog-ms:30000}")
    public void checkForStall() {
        try {
            String reason = findStallReason(LocalDateTime.now().minusMinutes(stallMinutes));
            if (reason == null) {
                opsAlertService.resolve(ALERT_SCHEDULER_STALLED, "MadEnroll: scheduler recovered", "Course polling is running again.");
            } else {
                opsAlertService.alert(ALERT_SCHEDULER_STALLED, "MadEnroll: scheduler stalled", reason);
            }
        } catch (Exception e) {
            log.error("[Scheduler] Stall watchdog failed.", e);
        }
    }

    /**
     * Detects a stalled scheduler: the heartbeat stopped, or courses are overdue while the fetch worker
     * has not started any fetch. A busy worker that falls behind is not a stall.
     *
     * @param cutoff now minus the stall threshold
     * @return human-readable reason, or null when polling is healthy or idle
     */
    private String findStallReason(LocalDateTime cutoff) {
        LocalDateTime heartbeat = lastHeartbeatAt;
        if (heartbeat != null && heartbeat.isBefore(cutoff)) {
            return "No scheduler heartbeat since " + heartbeat + " (server time).";
        }
        LocalDateTime lastStart = lastFetchStartedAt == null ? serviceStartedAt : lastFetchStartedAt;
        if (lastStart.isBefore(cutoff) && courseRepository.countDueForPolling(cutoff) > 0) {
            return "Courses are overdue but no fetch has started since " + lastStart + " (server time).";
        }
        return null;
    }

    private void recordFetchFailure(String courseKey) {
        int failures = consecutiveFetchFailures.incrementAndGet();
        if (failures >= crawlerFailureThreshold) {
            opsAlertService.alert(ALERT_CRAWLER_FAILURES, "MadEnroll: crawler failing",
                    failures + " consecutive course fetches failed. Last: " + courseKey
                            + " (" + crawler.getLastFailure() + ").");
        }
    }

    private void recordFetchSuccess() {
        int failures = consecutiveFetchFailures.getAndSet(0);
        if (failures >= crawlerFailureThreshold) {
            opsAlertService.resolve(ALERT_CRAWLER_FAILURES, "MadEnroll: crawler recovered",
                    "Fetching works again after " + failures + " consecutive failures.");
        }
    }

    /**
     * Logs once per doc id when enabled subscriptions point at a section that UW no longer returns,
     * because the package was cancelled or its doc id was re-issued. Those subscriptions cannot
     * receive alerts. This is the signal for deciding whether doc id changes need handling.
     *
     * @param courseKey term and course id, for the log line
     * @param infos latest section snapshots for the course
     * @param subsByDocId enabled subscriptions grouped by doc id
     */
    private void reportVanishedSubscribedSections(
            String courseKey,
            List<SectionInfo> infos,
            Map<String, List<UserSectionSubscription>> subsByDocId
    ) {
        Set<String> freshDocIds = infos.stream().map(SectionInfo::getDocId).collect(Collectors.toSet());
        subsByDocId.forEach((docId, docSubs) -> {
            if (!freshDocIds.contains(docId) && reportedVanishedDocIds.add(docId)) {
                log.warn("[Scheduler] Vanished section docId={} in course {}: no longer returned by UW, "
                        + "{} enabled subscription(s) cannot receive alerts.", docId, courseKey, docSubs.size());
            }
        });
    }

    /**
     * Calculates which alert action, if any, should be triggered by the transition.
     *
     * @param prev previous persisted section status
     * @param curr latest crawler status
     * @return alert action to dispatch
     */
    private AlertAction determineAction(StatusMapping prev, StatusMapping curr) {
        if (prev == null || prev == curr) {
            return AlertAction.NONE;
        }

        switch (curr) {
            case OPEN:
                return AlertAction.SEND_OPEN_EMAIL;
            case WAITLISTED:
                return (prev == StatusMapping.CLOSED) ? AlertAction.SEND_WAITLIST_EMAIL : AlertAction.NONE;
            default:
                return AlertAction.NONE;
        }
    }

    /**
     * Publishes one alert event for the async mail worker.
     *
     * @param action chosen alert action
     * @param recipientEmail notification recipient
     * @param info latest section snapshot
     */
    private void dispatchMail(AlertAction action, String recipientEmail, SectionInfo info, UUID subscriptionId) {
        if (action == AlertAction.SEND_OPEN_EMAIL) {
            log.info("[Scheduler] ALERT OPEN detected for {}", info.getSectionId());
            alertPublisherService.publishAlert(
                    AlertType.OPEN,
                    recipientEmail,
                    info.getSectionId(),
                    info.getCourseDisplayName(),
                    info.getTermCode(),
                    subscriptionId
            );
        } else if (action == AlertAction.SEND_WAITLIST_EMAIL) {
            log.info("[Scheduler] ALERT WAITLIST detected for {}", info.getSectionId());
            alertPublisherService.publishAlert(
                    AlertType.WAITLIST,
                    recipientEmail,
                    info.getSectionId(),
                    info.getCourseDisplayName(),
                    info.getTermCode(),
                    subscriptionId
            );
        }
    }

    /**
     * Persists the canonical course row shared by the incoming section snapshots.
     *
     * @param course existing canonical course row when available
     * @param info representative section snapshot carrying course metadata
     * @return persisted canonical course row
     */
    private Course upsertCourse(Course course, SectionInfo info) {
        Course targetCourse = course == null
                ? courseRepository.findByTermCodeAndSubjectIdAndCourseId(
                        info.getTermCode(), info.getSubjectId(), info.getCourseId())
                .orElseGet(() -> new Course(info.getTermCode(), info.getCourseId()))
                : course;
        targetCourse.setTermCode(info.getTermCode());
        targetCourse.setSubjectId(info.getSubjectId());
        targetCourse.setSubjectShortName(info.getSubjectShortName());
        targetCourse.setCatalogNumber(info.getCatalogNumber());
        return courseRepository.save(targetCourse);
    }

    private static String courseKey(String termCode, String subjectId, String courseId) {
        return termCode + ":" + subjectId + ":" + courseId;
    }

    /**
     * Adds one due course into the in-memory queue if it is not already waiting there.
     *
     * @param courseId UW 6-digit course id
     * @return true when the course was newly enqueued
     */
    private synchronized boolean enqueueCourseIfAbsent(UUID courseUuid, String courseId, String termCode, String subjectId) {
        String queueKey = courseKey(termCode, subjectId, courseId);
        QueuedCourse q = new QueuedCourse(courseUuid, courseId, termCode, subjectId, System.currentTimeMillis());
        if (!queuedCourseIds.add(queueKey)) {
            return false;
        }
        dueCourseQueue.offer(q);
        return true;
    }

    /**
     * Pops the next queued course id and removes its queued marker.
     *
     * @return next course id, or null when the queue is empty
     */
    private synchronized QueuedCourse pollNextCourseId() {
        QueuedCourse q = dueCourseQueue.poll();
        if (q != null) {
            queuedCourseIds.remove(courseKey(q.termCode(), q.subjectId(), q.courseId()));
        }
        return q;
    }

    /**
     * Resolves the canonical course row from a group of subscriptions that all belong to one course.
     *
     * @param subs enabled subscriptions attached to one course
     * @return canonical course row, or null when the group is malformed
     */
    private Course resolveCourse(List<UserSectionSubscription> subs) {
        if (subs == null || subs.isEmpty()) {
            return null;
        }
        UserSectionSubscription firstSub = subs.get(0);
        if (firstSub.getSection() == null) {
            return null;
        }
        return firstSub.getSection().getCourse();
    }

    /**
     * Detects changes that should reset backoff for polling cadence.
     * We treat status, open seats, and waitlist seats as the relevant freshness signals.
     *
     * @param previousStatus previously persisted section status
     * @param previousOpenSeats previously persisted open seat count
     * @param previousWaitlistSeats previously persisted waitlist seat count
     * @param latestInfo latest crawler snapshot
     * @return true when the enabled section materially changed
     */
    private boolean hasRelevantSeatOrStatusChange(
            StatusMapping previousStatus,
            Integer previousOpenSeats,
            Integer previousWaitlistSeats,
            SectionInfo latestInfo
    ) {
        return previousStatus != latestInfo.getStatus()
                || !Objects.equals(previousOpenSeats, latestInfo.getOpenSeats())
                || !Objects.equals(previousWaitlistSeats, latestInfo.getWaitlistSeats());
    }

    /**
     * Recomputes and stores the next poll time for one course after a successful fetch.
     * The chosen interval is driven by the most urgent enabled section in that course.
     *
     * @param course canonical course row
     * @param infos latest section snapshots for the course
     * @param subsByDocId enabled subscriptions grouped by doc id
     * @param relevantStateChanged whether any enabled section materially changed this round
     * @param polledAt actual poll timestamp for this course
     */
    private void updateNextPoll(
            Course course,
            List<SectionInfo> infos,
            Map<String, List<UserSectionSubscription>> subsByDocId,
            boolean relevantStateChanged,
            LocalDateTime polledAt
    ) {
        int nextUnchangedPollCount = relevantStateChanged ? 0 : safeUnchangedCount(course) + 1;
        int nextIntervalSeconds = determineNextIntervalSeconds(infos, subsByDocId, nextUnchangedPollCount);

        course.setLastPolledAt(polledAt);
        course.setUnchangedPollCount(relevantStateChanged ? 0 : nextUnchangedPollCount);
        course.setNextPollAt(polledAt.plusSeconds(nextIntervalSeconds));
        courseRepository.save(course);

        log.info("[Scheduler] Next poll for course {} in {}s at {} (unchangedCount={})",
                course.getCourseId(), nextIntervalSeconds, course.getNextPollAt(), course.getUnchangedPollCount());
    }

    /**
     * Schedules a conservative retry after a crawler failure so the course is retried soon,
     * but not immediately in a tight error loop.
     *
     * @param course canonical course row
     * @param polledAt failure timestamp
     */
    private void scheduleAfterFailure(Course course, LocalDateTime polledAt) {
        course.setLastPolledAt(polledAt);
        course.setNextPollAt(polledAt.plusSeconds(FETCH_FAILURE_RETRY_SECONDS));
        courseRepository.save(course);
    }

    private void scheduleAfterFailureSafely(Course course, LocalDateTime polledAt, String courseKey) {
        if (course == null) {
            log.warn("[Scheduler] Could not schedule retry for {} because the canonical course row was missing.", courseKey);
            return;
        }
        try {
            scheduleAfterFailure(course, polledAt);
        } catch (Exception e) {
            log.error("[Scheduler] Failed to schedule retry for {}", courseKey, e);
        }
    }

    private Course resolveCourseById(UUID courseUuid) {
        if (courseUuid == null) {
            return null;
        }
        return courseRepository.findById(courseUuid).orElse(null);
    }

    private void logSlowTask(String taskName, long startedAtMillis, String courseKey) {
        long durationMs = System.currentTimeMillis() - startedAtMillis;
        if (durationMs < slowTaskWarnMs) {
            return;
        }
        if (courseKey == null || courseKey.isBlank()) {
            log.warn("[Scheduler] {} task took {} ms, which exceeds the warn threshold {} ms.",
                    taskName, durationMs, slowTaskWarnMs);
            return;
        }
        log.warn("[Scheduler] {} task for {} took {} ms, which exceeds the warn threshold {} ms.",
                taskName, courseKey, durationMs, slowTaskWarnMs);
    }

    /**
     * Chooses the next polling interval for a course by looking only at enabled sections
     * and taking the minimum interval among them.
     *
     * @param infos latest section snapshots for one course
     * @param subsByDocId enabled subscriptions grouped by doc id
     * @param unchangedPollCount consecutive polls with no relevant change
     * @return next interval in seconds
     */
    private int determineNextIntervalSeconds(
            List<SectionInfo> infos,
            Map<String, List<UserSectionSubscription>> subsByDocId,
            int unchangedPollCount
    ) {
        return infos.stream()
                .filter(info -> subsByDocId.containsKey(info.getDocId()))
                .mapToInt(info -> calculateIntervalSeconds(info, unchangedPollCount))
                .min()
                .orElse(CLOSED_INTERVAL_SECONDS);
    }

    /**
     * Maps one section snapshot to its polling interval according to the current strategy.
     *
     * @param info latest section snapshot
     * @param unchangedPollCount consecutive polls with no relevant change
     * @return next interval in seconds for this section
     */
    private int calculateIntervalSeconds(SectionInfo info, int unchangedPollCount) {
        if (info.getStatus() == StatusMapping.OPEN) {
            int openSeats = safeSeatCount(info.getOpenSeats());
            if (openSeats == 1) {
                return applyLinearBackoff(ONE_SEAT_BASE_INTERVAL_SECONDS, ONE_SEAT_LINEAR_STEP_SECONDS, ONE_SEAT_OPEN_MAX_INTERVAL_SECONDS, unchangedPollCount);
            }
            if (openSeats >= 2) {
                return applyExponentialBackoff(MULTI_SEAT_BASE_INTERVAL_SECONDS, MULTI_SEAT_OPEN_MAX_INTERVAL_SECONDS, unchangedPollCount);
            }
        }

        if (info.getStatus() == StatusMapping.WAITLISTED) {
            int waitlistSeats = safeSeatCount(info.getWaitlistSeats());
            if (waitlistSeats == 1) {
                return applyLinearBackoff(ONE_SEAT_BASE_INTERVAL_SECONDS, ONE_SEAT_LINEAR_STEP_SECONDS, ONE_SEAT_WAITLIST_MAX_INTERVAL_SECONDS, unchangedPollCount);
            }
            if (waitlistSeats >= 2) {
                return applyExponentialBackoff(MULTI_SEAT_BASE_INTERVAL_SECONDS, MULTI_SEAT_WAITLIST_MAX_INTERVAL_SECONDS, unchangedPollCount);
            }
        }

        return CLOSED_INTERVAL_SECONDS;
    }

    /**
     * Applies a linear backoff such as 5s, 10s, 15s, capped at a maximum.
     *
     * @param baseSeconds starting interval
     * @param stepSeconds linear increment per unchanged poll
     * @param maxSeconds cap
     * @param unchangedPollCount consecutive polls with no relevant change
     * @return interval in seconds
     */
    private int applyLinearBackoff(int baseSeconds, int stepSeconds, int maxSeconds, int unchangedPollCount) {
        return Math.min(baseSeconds + (unchangedPollCount * stepSeconds), maxSeconds);
    }

    /**
     * Applies an exponential backoff such as 20s, 40s, 80s, capped at a maximum.
     *
     * @param baseSeconds starting interval
     * @param maxSeconds cap
     * @param unchangedPollCount consecutive polls with no relevant change
     * @return interval in seconds
     */
    private int applyExponentialBackoff(int baseSeconds, int maxSeconds, int unchangedPollCount) {
        long interval = (long) baseSeconds << Math.min(32,Math.max(0,unchangedPollCount));
        return (int) Math.min(interval, maxSeconds);
    }

    /**
     * Normalizes nullable seat counts from crawler snapshots into non-negative integers.
     *
     * @param seatCount nullable seat count
     * @return zero when null, otherwise the original seat count
     */
    private int safeSeatCount(Integer seatCount) {
        return seatCount == null ? 0 : seatCount;
    }

    /**
     * Normalizes the stored unchanged poll counter from the course row.
     *
     * @param course canonical course row
     * @return zero when null, otherwise the stored unchanged count
     */
    private int safeUnchangedCount(Course course) {
        return course.getUnchangedPollCount() == null ? 0 : course.getUnchangedPollCount();
    }

    private long refreshCurrentFetchIntervalMs() {
        currentFetchIntervalMs = determineFetchIntervalMs(LocalTime.now(MADISON_ZONE).getHour());
        return currentFetchIntervalMs;
    }

    /**
     * Picks the global fetch interval for an hour of the day in Madison (DST-aware):
     * 08:00-18:00 high, 01:00-08:00 low, otherwise mid.
     *
     * @param madisonHour hour of day in America/Chicago, 0-23
     * @return fetch interval in milliseconds
     */
    long determineFetchIntervalMs(int madisonHour) {
        if (madisonHour >= 8 && madisonHour < 18) {
            return fetchIntervalHighMs;
        }
        if (madisonHour >= 1 && madisonHour < 8) {
            return fetchIntervalLowMs;
        }
        return fetchIntervalMidMs;
    }

    /**
     * Records one fetch for the admin throughput and latency figures: how long the course waited in
     * the queue after it became due, and how long since its previous fetch (its revisit time).
     *
     * @param courseKey termCode:subjectId:courseId
     * @param enqueuedAtMillis when the heartbeat queued the course
     * @param startedAtMillis when this fetch started
     */
    synchronized void recordFetch(String courseKey, long enqueuedAtMillis, long startedAtMillis) {
        Long previousStartedAt = lastFetchStartedAtByCourse.put(courseKey, startedAtMillis);
        Long revisitMs = previousStartedAt == null || startedAtMillis - previousStartedAt > MAX_REVISIT_SAMPLE_MS
                ? null
                : startedAtMillis - previousStartedAt;
        recentFetches.addLast(new FetchSample(startedAtMillis, Math.max(0, startedAtMillis - enqueuedAtMillis), revisitMs));
        pruneFetchMetrics(startedAtMillis);
    }

    private void pruneFetchMetrics(long nowMillis) {
        while (!recentFetches.isEmpty() && nowMillis - recentFetches.peekFirst().startedAtMillis() > FETCH_METRICS_WINDOW_MS) {
            recentFetches.removeFirst();
        }
        lastFetchStartedAtByCourse.values().removeIf(startedAt -> nowMillis - startedAt > MAX_REVISIT_SAMPLE_MS);
    }

    /**
     * Fills the throughput and latency figures over the last {@link #FETCH_METRICS_WINDOW_MS}.
     * Right after a restart the rate is taken over the uptime so far, not the whole window.
     *
     * @param dto snapshot to fill
     * @param nowMillis current time
     */
    synchronized void fillFetchMetrics(SchedulerStatusRespDto dto, long nowMillis) {
        pruneFetchMetrics(nowMillis);
        long windowMs = Math.max(1, Math.min(FETCH_METRICS_WINDOW_MS, nowMillis - serviceStartedAtMillis));
        long queueWaitTotalMs = 0;
        long maxQueueWaitMs = 0;
        long revisitTotalMs = 0;
        int revisitCount = 0;
        for (FetchSample sample : recentFetches) {
            queueWaitTotalMs += sample.queueWaitMs();
            maxQueueWaitMs = Math.max(maxQueueWaitMs, sample.queueWaitMs());
            if (sample.revisitMs() != null) {
                revisitTotalMs += sample.revisitMs();
                revisitCount++;
            }
        }
        int fetchCount = recentFetches.size();
        QueuedCourse head = dueCourseQueue.peek();
        dto.setMetricsWindowMinutes(FETCH_METRICS_WINDOW_MS / 60_000);
        dto.setRecentFetchCount(fetchCount);
        dto.setFetchesPerMinute(fetchCount * 60_000.0 / windowMs);
        dto.setAvgQueueWaitMs(fetchCount == 0 ? null : queueWaitTotalMs / fetchCount);
        dto.setMaxQueueWaitMs(fetchCount == 0 ? null : maxQueueWaitMs);
        dto.setAvgRevisitMs(revisitCount == 0 ? null : revisitTotalMs / revisitCount);
        dto.setOldestQueuedWaitMs(head == null ? null : Math.max(0, nowMillis - head.enqueuedAtMillis()));
    }

    /**
     * Returns an internal scheduler snapshot for admin diagnostics.
     *
     * @return scheduler status snapshot
     */
    public synchronized SchedulerStatusRespDto getSchedulerStatus() {
        LocalDateTime now = LocalDateTime.now();
        SchedulerStatusRespDto dto = new SchedulerStatusRespDto();
        dto.setObservedAt(now);
        dto.setHeartbeatIntervalMs(heartbeatIntervalMs);
        dto.setFetchIntervalMs(refreshCurrentFetchIntervalMs());
        dto.setActiveCourseCount(subscriptionRepository.countDistinctEnabledActiveCourses());
        dto.setDueCourseCount(courseRepository.countDueForPolling(now));
        dto.setQueueSize(dueCourseQueue.size());
        dto.setQueuedCourseIds(List.copyOf(dueCourseQueue.stream()
                .map(q -> courseKey(q.termCode(), q.subjectId(), q.courseId()))
                .toList()));
        dto.setLastHeartbeatAt(lastHeartbeatAt);
        dto.setLastFetchStartedAt(lastFetchStartedAt);
        dto.setLastFetchFinishedAt(lastFetchFinishedAt);
        dto.setLastFetchedCourseId(lastFetchedCourseId);
        fillFetchMetrics(dto, System.currentTimeMillis());
        return dto;
    }

    public record QueuedCourse(UUID courseUuid, String courseId, String termCode, String subjectId, long enqueuedAtMillis) {
    }

    private record FetchSample(long startedAtMillis, long queueWaitMs, Long revisitMs) {
    }

}
