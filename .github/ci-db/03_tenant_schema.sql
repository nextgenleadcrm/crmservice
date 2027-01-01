-- =====================================================================================================
-- CRM (wacrm) - tenant schema template. deploy-crm-db.ps1 replaces __TENANT_SCHEMA__ (e.g. acmedata)
-- and __TENANT_ID__ (the tenant uuid) before running it. Run once per schema; re-running fails on the existing tables (add a migration instead).
-- The table list is from docs/plans/03-data-model.md; ms-messaging's job table is copied from School ERP.
-- =====================================================================================================
CREATE SCHEMA IF NOT EXISTS __TENANT_SCHEMA__;
SET search_path TO __TENANT_SCHEMA__, common, public;

-- Copy ms-messaging's job table from School ERP's database/master/03_tenant_schema.sql (__TENANT_SCHEMA__.job).

-- ===== branches (docs/plans/10-multiple-numbers.md): a hospital or location of the tenant, a row, not a schema =====
CREATE TABLE branch (
    id          uuid         PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id   varchar(100) NOT NULL,
    code        text         NOT NULL UNIQUE,      -- short code, e.g. 'MAIN', 'ANDHERI'
    name        text         NOT NULL,             -- shown on screens and in templates
    address     text,
    phone       text,                             -- the branch's number in +E.164, for templates ({{BRANCH_PHONE}}); see release 2.11
    active      boolean      NOT NULL DEFAULT true,
    created_at  timestamptz  NOT NULL DEFAULT now()
);

-- The branches a rep or manager works at. Admins see every branch and need no rows here.
CREATE TABLE user_branch (
    user_id     uuid         NOT NULL REFERENCES common.users(id),
    branch_id   uuid         NOT NULL REFERENCES branch(id),
    tenant_id   varchar(100) NOT NULL,
    PRIMARY KEY (user_id, branch_id)
);
CREATE INDEX ix_user_branch_branch ON user_branch(branch_id);

-- ===== routing: reps =====
CREATE TABLE rep_profile (
    user_id             uuid         PRIMARY KEY REFERENCES common.users(id),
    tenant_id           varchar(100) NOT NULL,
    max_active_leads    int          NOT NULL DEFAULT 30 CHECK (max_active_leads > 0),
    max_new_per_hour    int          NOT NULL DEFAULT 8  CHECK (max_new_per_hour > 0),
    weight              numeric(3,2) NOT NULL DEFAULT 1.00 CHECK (weight > 0 AND weight <= 2),
    status              text         NOT NULL DEFAULT 'OFFLINE'
                        CHECK (status IN ('ONLINE','BREAK','OFFLINE','LEAVE')),
    status_changed_at   timestamptz  NOT NULL DEFAULT now(),
    last_seen_at        timestamptz,
    last_assigned_at    timestamptz,
    available_until     timestamptz,                                    -- set in the mobile app: stays ONLINE with the app closed until then (plan 32, 5.2)
    admin_takes_leads   boolean      NOT NULL DEFAULT false             -- an admin's "I also take leads" (plan 43); read only for users with role ADMIN
);

CREATE TABLE rep_shift (
    id           uuid         PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id    varchar(100) NOT NULL,
    user_id      uuid         NOT NULL REFERENCES common.users(id),
    day_of_week  smallint     NOT NULL CHECK (day_of_week BETWEEN 1 AND 7),  -- 1 = Monday (ISO)
    start_time   time         NOT NULL,
    end_time     time         NOT NULL CHECK (end_time > start_time)
);
CREATE INDEX ix_rep_shift_user ON rep_shift(user_id, day_of_week);

-- ===== business hours (docs/plans/18-second-tenant.md, S4): when the tenant is open, in IST =====
-- The first-reply SLA clock runs only inside these hours, and a customer who writes outside them is told when it opens next.
-- Each rep's own shift is rep_shift above. One row for each ISO weekday (1 = Monday ... 7 = Sunday); open_time and close_time
-- both NULL means closed that day. A tenant starts with Monday to Saturday 10:00-19:00 and Sunday closed, which is what the
-- service did before the hours were a table. Edited in Settings > Hours (admins). A day with no row is closed; a table with no
-- open day at all is read as the default hours, so a mistake can't stop routing.
CREATE TABLE business_hours (
    day_of_week  smallint    PRIMARY KEY CHECK (day_of_week BETWEEN 1 AND 7),
    open_time    time,
    close_time   time,
    updated_by   uuid,                                -- the admin who last saved it; empty on the seeded rows
    updated_at   timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT business_hours_pair_check  CHECK ((open_time IS NULL) = (close_time IS NULL)),
    CONSTRAINT business_hours_order_check CHECK (open_time IS NULL OR (open_time < close_time AND close_time < time '24:00:00'))
);
INSERT INTO business_hours (day_of_week, open_time, close_time) VALUES
    (1, '10:00', '19:00'), (2, '10:00', '19:00'), (3, '10:00', '19:00'), (4, '10:00', '19:00'), (5, '10:00', '19:00'),
    (6, '10:00', '19:00'), (7, NULL, NULL);

CREATE TABLE skill (
    id         uuid         PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id  varchar(100) NOT NULL,
    type       text         NOT NULL CHECK (type IN ('LANGUAGE','PRODUCT','REGION')),
    code       text         NOT NULL,             -- e.g. 'hi', 'product-a', 'south'
    label      text         NOT NULL,
    UNIQUE (type, code)
);

CREATE TABLE rep_skill (
    user_id    uuid         NOT NULL REFERENCES common.users(id),
    skill_id   uuid         NOT NULL REFERENCES skill(id),
    tenant_id  varchar(100) NOT NULL,
    PRIMARY KEY (user_id, skill_id)
);

-- ===== contact (wacrm names) =====
CREATE TABLE contacts (
    id                uuid         PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id         varchar(100) NOT NULL,
    phone             text         NOT NULL DEFAULT '',   -- E.164; '' when Meta sends only a username ID
    phone_normalized  text GENERATED ALWAYS AS (regexp_replace(phone, '\D', '', 'g')) STORED,  -- as in wacrm
    wa_user_id        text,                               -- WhatsApp business-scoped user ID, when sent
    name              text,                               -- WhatsApp profile name, editable
    email             text,
    city              text,                               -- lead routing addition
    language          text,                               -- lead routing addition: a skill code
    delivery_address  text,                               -- the delivery address saved from a product lead ("Save address to contact")
    consent_at        timestamptz,                        -- first inbound message = consent to be contacted
    created_at        timestamptz  NOT NULL DEFAULT now(),
    updated_at        timestamptz  NOT NULL DEFAULT now(),
    CHECK (phone <> '' OR wa_user_id IS NOT NULL)
);
CREATE UNIQUE INDEX ux_contacts_phone      ON contacts(phone_normalized) WHERE phone_normalized <> '';
CREATE UNIQUE INDEX ux_contacts_wa_user_id ON contacts(wa_user_id)       WHERE wa_user_id IS NOT NULL;

-- ===== inbox (wacrm names) =====
CREATE TABLE conversations (
    id                 uuid         PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id          varchar(100) NOT NULL,
    contact_id         uuid         NOT NULL REFERENCES contacts(id),          -- one conversation per contact per branch
    branch_id          uuid         NOT NULL REFERENCES branch(id),
    status             text         NOT NULL DEFAULT 'open' CHECK (status IN ('open','pending','closed')),
    assigned_agent_id  uuid         REFERENCES common.users(id),               -- set together with the lead's owner
    last_message_text  text,
    last_message_at    timestamptz,
    unread_count       int          NOT NULL DEFAULT 0,
    first_inbound_at   timestamptz,
    last_inbound_at    timestamptz,                                            -- drives the 24 h window
    last_reply_at      timestamptz,
    phone_number_id    text,                                                   -- the WhatsApp number the customer last wrote to; replies go out from it
    closed_at          timestamptz,
    created_at         timestamptz  NOT NULL DEFAULT now(),
    updated_at         timestamptz  NOT NULL DEFAULT now()
);
CREATE UNIQUE INDEX ux_conversations_contact_branch ON conversations(contact_id, branch_id);
CREATE INDEX ix_conversations_agent ON conversations(assigned_agent_id, last_message_at DESC);

CREATE TABLE messages (
    id                    uuid         PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id             varchar(100) NOT NULL,
    conversation_id       uuid         NOT NULL REFERENCES conversations(id),
    phone_number_id       text,                     -- the business number this message went through (or arrived on)
    sender_type           text         NOT NULL CHECK (sender_type IN ('customer','agent','bot')),
    sender_id             uuid         REFERENCES common.users(id),     -- the rep; NULL for customer or bot
    content_type          text         NOT NULL DEFAULT 'text'
        CHECK (content_type IN ('text','image','document','audio','video','location','template','interactive')),
    content_text          text,
    media_url             text,                     -- MVP: our media link for the Meta media ID
    media_type            text,
    template_name         text,
    interactive_payload   jsonb,                    -- the buttons or list we sent
    interactive_reply_id  text,                     -- the button or row the customer picked
    message_id            text         UNIQUE,      -- Meta's message ID: idempotency and status updates
    status                text         NOT NULL DEFAULT 'sent'
        CHECK (status IN ('sending','sent','delivered','read','failed')),
    error_code            int,
    error_title           text,
    error_details         text,
    created_at            timestamptz  NOT NULL DEFAULT now()
);
CREATE INDEX ix_messages_conversation ON messages(conversation_id, created_at);
-- The sent messages that carried a flow file (plan 24): the clean-up keeps a file a conversation still shows
CREATE INDEX IF NOT EXISTS ix_messages_flow_media ON messages (media_url) WHERE media_url LIKE 'flow-media:%';
-- The files customers send (docs/plans/31-inbound-media.md): photos, voice notes, videos and documents, fetched from Meta by the
-- channel.inbound-media job. Meta keeps a received file for 7 days. messages.media_url stays 'meta-media:<id>'. In the tenant
-- schema, because a file can be a medical photo or report; it is only read through its conversation's access check.
CREATE TABLE IF NOT EXISTS message_media (
    message_id     uuid        PRIMARY KEY REFERENCES messages(id) ON DELETE CASCADE,
    state          text        NOT NULL DEFAULT 'PENDING',
    file_name      text,                                    -- as the customer named it (documents only)
    content_type   text,
    size_bytes     bigint,                                  -- also set for a file that is too big to keep
    bytes          bytea,
    last_error     text,                                    -- Meta's reason, for the operator; never a token or a link
    requested_at   timestamptz NOT NULL DEFAULT now(),      -- when the job was last queued
    fetched_at     timestamptz,
    CONSTRAINT message_media_state_check CHECK (state IN ('PENDING','READY','FAILED','EXPIRED','TOO_BIG')),
    CONSTRAINT message_media_file_name_check CHECK (char_length(file_name) <= 200),
    CONSTRAINT message_media_bytes_check CHECK ((state = 'READY') = (bytes IS NOT NULL) AND octet_length(bytes) <= 20971520)
);
CREATE INDEX IF NOT EXISTS ix_message_media_waiting ON message_media (requested_at) WHERE state IN ('PENDING','FAILED');

-- ===== sales: the Leads pipeline (wacrm names) =====
CREATE TABLE pipelines (
    id          uuid         PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id   varchar(100) NOT NULL,
    code        text         UNIQUE,                 -- 'LEADS' (addition: code finds the pipeline by it)
    name        text         NOT NULL,
    created_at  timestamptz  NOT NULL DEFAULT now()
);

CREATE TABLE pipeline_stages (
    id           uuid         PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id    varchar(100) NOT NULL,
    pipeline_id  uuid         NOT NULL REFERENCES pipelines(id),
    code         text         NOT NULL,              -- NEW, CONTACTED, QUALIFIED, FOLLOW_UP (addition)
    name         text         NOT NULL,
    position     int          NOT NULL DEFAULT 0,
    color        text         NOT NULL DEFAULT '#3b82f6',
    created_at   timestamptz  NOT NULL DEFAULT now(),
    UNIQUE (pipeline_id, code)
);

CREATE TABLE lost_reason (
    code       text         PRIMARY KEY,             -- PRICE, NO_RESPONSE, BOUGHT_ELSEWHERE, NOT_ELIGIBLE, OTHER
    tenant_id  varchar(100) NOT NULL,
    label      text         NOT NULL,
    active     boolean      NOT NULL DEFAULT true
);

CREATE TABLE deals (                                 -- a lead is a deal in the LEADS pipeline
    id                 uuid          PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id          varchar(100)  NOT NULL,
    pipeline_id        uuid          NOT NULL REFERENCES pipelines(id),
    stage_id           uuid          NOT NULL REFERENCES pipeline_stages(id),
    contact_id         uuid          NOT NULL REFERENCES contacts(id),
    conversation_id    uuid          REFERENCES conversations(id),
    branch_id          uuid          NOT NULL REFERENCES branch(id),   -- the lead's branch, for its doctor, appointments and reports; it does not pick the rep (rep_number does)
    entry_number       text,         -- the WhatsApp phone_number_id, or the ExoPhone in E.164, it came in on
    title              text          NOT NULL,       -- e.g. "Ravi Kumar · Product A"
    value              numeric(12,2) NOT NULL DEFAULT 0,
    currency           text          NOT NULL DEFAULT 'INR',
    notes              text,
    status             text          NOT NULL DEFAULT 'open' CHECK (status IN ('open','won','lost')),
    assigned_to        uuid          REFERENCES common.users(id),    -- the owner; NULL = queued
    -- lead additions
    channel            text          NOT NULL CHECK (channel IN ('WHATSAPP','CALL','MANUAL')),
    source             text,                         -- 'ctwa_ad:<ad_id>', 'website', 'old_number:<n>', ...
    product            text,                         -- skill code
    quantity           integer       CONSTRAINT ck_deals_quantity CHECK (quantity IS NULL OR quantity BETWEEN 1 AND 9999),  -- product leads
    size               text,                         -- product leads: the size asked for
    delivery_address   text,                         -- product leads: where the order goes
    lost_reason        text          REFERENCES lost_reason(code),
    first_response_at  timestamptz,
    next_follow_up_at  timestamptz,
    closed_at          timestamptz,
    created_at         timestamptz   NOT NULL DEFAULT now(),
    updated_at         timestamptz   NOT NULL DEFAULT now(),
    version            int           NOT NULL DEFAULT 0,             -- optimistic locking
    CHECK (status <> 'lost' OR lost_reason IS NOT NULL)
);
-- At most one open deal per contact, per pipeline and per branch: the "one open lead per contact per branch" rule
CREATE UNIQUE INDEX ux_deals_one_open_per_contact ON deals(pipeline_id, contact_id, branch_id) WHERE status = 'open';
CREATE INDEX ix_deals_branch_status ON deals(branch_id, status);
CREATE INDEX ix_deals_owner_status ON deals(assigned_to, status);
CREATE INDEX ix_deals_contact      ON deals(contact_id, created_at DESC);

CREATE TABLE task (
    id          uuid         PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id   varchar(100) NOT NULL,
    deal_id     uuid         NOT NULL REFERENCES deals(id),
    owner_id    uuid         REFERENCES common.users(id),
    type        text         NOT NULL CHECK (type IN ('CALLBACK','FOLLOW_UP')),
    due_at      timestamptz  NOT NULL,
    done_at     timestamptz,
    created_at  timestamptz  NOT NULL DEFAULT now()
);
CREATE INDEX ix_task_owner_due ON task(owner_id, due_at) WHERE done_at IS NULL;
CREATE INDEX IF NOT EXISTS ix_task_deal ON task(deal_id);   -- a lead's open call-back (release 2.19)

-- ===== routing: state and history per lead =====
CREATE TABLE lead_routing (
    deal_id            uuid         PRIMARY KEY REFERENCES deals(id),
    tenant_id          varchar(100) NOT NULL,
    assigned_at        timestamptz,
    sla_due_at         timestamptz,                  -- first-reply deadline; NULL once answered or closed
    reroute_count      int          NOT NULL DEFAULT 0,
    escalated          boolean      NOT NULL DEFAULT false,
    queued_at          timestamptz,                  -- set while the lead waits in the queue
    queued_alert_sent  boolean      NOT NULL DEFAULT false
);
CREATE INDEX ix_lead_routing_sla      ON lead_routing(sla_due_at) WHERE sla_due_at IS NOT NULL;
CREATE INDEX ix_lead_routing_queue    ON lead_routing(queued_at)  WHERE queued_at IS NOT NULL;
CREATE INDEX ix_lead_routing_assigned ON lead_routing(assigned_at);

CREATE TABLE assignment (
    id             uuid         PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id      varchar(100) NOT NULL,
    deal_id        uuid         NOT NULL REFERENCES deals(id),
    from_user_id   uuid         REFERENCES common.users(id),
    to_user_id     uuid         REFERENCES common.users(id),     -- NULL = sent to the queue
    reason         text         NOT NULL
        CHECK (reason IN ('NEW','STICKY','SLA_REROUTE','MANUAL','QUEUE_DRAIN','CALL_ANSWERED','QUEUED','ESCALATED')),
    load_snapshot  jsonb,                                         -- scores of candidates, for auditing fairness
    created_by     uuid         REFERENCES common.users(id),     -- NULL = system
    note           text,
    created_at     timestamptz  NOT NULL DEFAULT now()
);
CREATE INDEX ix_assignment_deal ON assignment(deal_id, created_at);

CREATE TABLE alert (
    id          uuid         PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id   varchar(100) NOT NULL,
    type        text         NOT NULL CHECK (type IN ('QUEUE_WAIT','ESCALATION','INTEGRATION_ERROR')),
    deal_id     uuid         REFERENCES deals(id),
    message     text         NOT NULL,
    acked_by    uuid         REFERENCES common.users(id),
    acked_at    timestamptz,
    created_at  timestamptz  NOT NULL DEFAULT now()
);

-- ===== channel: calls and raw webhooks =====
CREATE TABLE call_log (
    id               uuid         PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id        varchar(100) NOT NULL,
    deal_id          uuid         REFERENCES deals(id),
    contact_id       uuid         NOT NULL REFERENCES contacts(id),
    exotel_call_sid  text         NOT NULL UNIQUE,
    from_e164        text         NOT NULL,
    answered_by      uuid         REFERENCES common.users(id),
    dial_status      text,                            -- completed, no-answer, busy, failed
    duration_sec     int,
    recording_url    text,
    started_at       timestamptz  NOT NULL DEFAULT now()
);

CREATE TABLE webhook_event (
    id            uuid         PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id     varchar(100) NOT NULL,
    source        text         NOT NULL CHECK (source IN ('WHATSAPP','EXOTEL')),
    payload       jsonb        NOT NULL,
    received_at   timestamptz  NOT NULL DEFAULT now(),
    processed_at  timestamptz,
    error         text
);
CREATE INDEX ix_webhook_unprocessed ON webhook_event(received_at) WHERE processed_at IS NULL;

-- ===== automation: the 2-question bot (a flow replaces it in the platform) =====
CREATE TABLE bot_session (
    contact_id  uuid         PRIMARY KEY REFERENCES contacts(id),
    tenant_id   varchar(100) NOT NULL,
    deal_id     uuid         NOT NULL REFERENCES deals(id),
    step        text         NOT NULL,                -- ASK_LANGUAGE, ASK_PRODUCT, ASK_BRANCH, DONE
    answers     jsonb        NOT NULL DEFAULT '{}'::jsonb,
    started_at  timestamptz  NOT NULL DEFAULT now(),
    updated_at  timestamptz  NOT NULL DEFAULT now()
);

-- The bot's questions and button labels, editable by an admin. One row per tenant; without it the built-in texts apply.
CREATE TABLE IF NOT EXISTS bot_settings (
    tenant_id          varchar(100) PRIMARY KEY,
    language_question  text         NOT NULL,
    label_english      text         NOT NULL,
    label_hindi        text         NOT NULL,
    label_other        text         NOT NULL,
    product_question   text         NOT NULL,
    branch_question    text,                          -- asked when the tenant has 2+ active branches; NULL = the built-in text
    after_hours_text   text,                          -- the reply to a new lead outside hours; NULL = the built-in text
    updated_at         timestamptz  NOT NULL DEFAULT now(),
    updated_by         text
);

-- ===== automation: WhatsApp flows (plan 16). The bot becomes the "Lead intake" flow. =====
-- Which engine answers a new lead: the fixed bot (BOT, the default without a row) or the flows (FLOW)
CREATE TABLE IF NOT EXISTS flow_settings (
    tenant_id   varchar(100) PRIMARY KEY,
    engine      text         NOT NULL DEFAULT 'BOT' CHECK (engine IN ('BOT', 'FLOW')),
    updated_at  timestamptz  NOT NULL DEFAULT now(),
    updated_by  uuid
);

CREATE TABLE IF NOT EXISTS flow (
    id               uuid         PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id        varchar(100) NOT NULL,
    name             text         NOT NULL,
    description      text,
    status           text         NOT NULL DEFAULT 'DRAFT' CHECK (status IN ('DRAFT', 'ACTIVE', 'ARCHIVED')),
    trigger_type     text         NOT NULL CHECK (trigger_type IN ('NEW_LEAD', 'KEYWORD', 'MANUAL', 'TEMPLATE_REPLY')),
    trigger_config   jsonb        NOT NULL DEFAULT '{}',
    branch_id        uuid         REFERENCES branch(id),   -- NULL = every branch
    entry_node_key   text,                                 -- required to activate
    fallback_policy  jsonb        NOT NULL DEFAULT '{"onUnknownReply":"REPROMPT","maxReprompts":2,"timeoutMinutes":2,"onExhaust":"ROUTE"}',
    version          int          NOT NULL DEFAULT 1,
    run_count        int          NOT NULL DEFAULT 0,
    last_run_at      timestamptz,
    created_by       uuid,
    updated_by       uuid,
    created_at       timestamptz  NOT NULL DEFAULT now(),
    updated_at       timestamptz  NOT NULL DEFAULT now()
);
-- At most one active new-lead flow per branch, and one for every branch
CREATE UNIQUE INDEX IF NOT EXISTS ux_flow_new_lead ON flow (COALESCE(branch_id, '00000000-0000-0000-0000-000000000000'::uuid))
    WHERE status = 'ACTIVE' AND trigger_type = 'NEW_LEAD';

-- The steps of a flow. Edges live in config (next, true_next, each button's next), by node_key.
CREATE TABLE IF NOT EXISTS flow_node (
    id          uuid  PRIMARY KEY DEFAULT gen_random_uuid(),
    flow_id     uuid  NOT NULL REFERENCES flow(id) ON DELETE CASCADE,
    node_key    text  NOT NULL CHECK (node_key ~ '^[a-z0-9_]{1,40}$'),
    node_type   text  NOT NULL CHECK (node_type IN ('start', 'send_message', 'send_link', 'send_image', 'send_document', 'send_buttons', 'send_list', 'collect_input', 'ai_reply', 'condition',
                                                   'set_field', 'book_appointment', 'ask_call_permission', 'wait_call_permission',
                                                   'send_template', 'start_flow', 'route', 'end')),
    config      jsonb NOT NULL DEFAULT '{}',
    position_x  int   NOT NULL DEFAULT 0,   -- for the canvas (plan 16, Phase 4)
    position_y  int   NOT NULL DEFAULT 0,
    UNIQUE (flow_id, node_key)
);

-- (migration release-2.9/2027-01-02-flow-send-image.sql)
-- The files of flow steps (plan 24): the picture of a send_image step or above an Ask with buttons step (a JPG or PNG of up to
-- 5 MB), or the PDF of a send_document step (up to 10 MB). A step names its file by id in its config (image_id or
-- document_id), so a duplicated flow shares it. Meta's media id per sending number is kept in whatsapp_media_upload (by
-- sha256). A file no step names is removed a day after its upload (FlowMedia.cleanUp, on each save).
CREATE TABLE IF NOT EXISTS flow_media (
    id            uuid        PRIMARY KEY DEFAULT gen_random_uuid(),
    content_type  text        NOT NULL,
    file_name     text        NOT NULL CHECK (char_length(file_name) <= 200),
    bytes         bytea       NOT NULL,
    sha256        text        NOT NULL,
    uploaded_by   uuid        REFERENCES common.users(id),
    uploaded_at   timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT flow_media_content_type_check CHECK (content_type IN ('image/jpeg', 'image/png', 'application/pdf')),
    CONSTRAINT flow_media_bytes_check
        CHECK (octet_length(bytes) BETWEEN 1 AND CASE WHEN content_type = 'application/pdf' THEN 10485760 ELSE 5242880 END)
);

-- One customer going through a flow. At most one ACTIVE run per contact.
CREATE TABLE IF NOT EXISTS flow_run (
    id                uuid         PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id         varchar(100) NOT NULL,
    flow_id           uuid         NOT NULL REFERENCES flow(id),
    flow_version      int          NOT NULL,
    contact_id        uuid         NOT NULL REFERENCES contacts(id),
    deal_id           uuid         REFERENCES deals(id),
    status            text         NOT NULL DEFAULT 'ACTIVE' CHECK (status IN
                      ('ACTIVE', 'COMPLETED', 'ROUTED', 'TIMED_OUT', 'TAKEN_OVER', 'FAILED')),
    current_node_key  text,
    vars              jsonb        NOT NULL DEFAULT '{}',
    reprompt_count    int          NOT NULL DEFAULT 0,
    started_at        timestamptz  NOT NULL DEFAULT now(),
    last_advanced_at  timestamptz  NOT NULL DEFAULT now(),
    ended_at          timestamptz,
    end_reason        text
);
CREATE UNIQUE INDEX IF NOT EXISTS ux_flow_run_active ON flow_run(contact_id) WHERE status = 'ACTIVE';
CREATE INDEX IF NOT EXISTS ix_flow_run_waiting ON flow_run(last_advanced_at) WHERE status = 'ACTIVE';
CREATE INDEX IF NOT EXISTS ix_flow_run_flow ON flow_run(flow_id, started_at DESC);
CREATE INDEX IF NOT EXISTS ix_flow_run_deal ON flow_run(deal_id) WHERE status = 'ACTIVE';

-- What happened in a run, in order: for the run history (plan 16, Phase 2)
CREATE TABLE IF NOT EXISTS flow_run_event (
    id          bigserial   PRIMARY KEY,
    run_id      uuid        NOT NULL REFERENCES flow_run(id) ON DELETE CASCADE,
    event_type  text        NOT NULL,   -- STARTED, SENT, SKIPPED, REPLY, AI_REPLY, AI_HANDOFF, FALLBACK, TIMEOUT, ROUTED, COMPLETED, TAKEN_OVER, ERROR
    node_key    text,
    payload     jsonb       NOT NULL DEFAULT '{}',
    created_at  timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS ix_flow_run_event_run ON flow_run_event(run_id, created_at);

-- How long a signed-in user may be idle before the web app signs them out. An admin sets it on Settings > Session.
-- Without a row the default (30 minutes) applies.
CREATE TABLE IF NOT EXISTS session_settings (
    tenant_id     varchar(100) PRIMARY KEY,
    idle_minutes  int          NOT NULL CHECK (idle_minutes BETWEEN 5 AND 480),
    updated_at    timestamptz  NOT NULL DEFAULT now(),
    updated_by    text
);

-- WhatsApp voice calls (plan 11): one row per call Meta tells us about
CREATE TABLE IF NOT EXISTS whatsapp_call (
    id               text         PRIMARY KEY,                       -- Meta's call id
    tenant_id        varchar(100) NOT NULL,
    deal_id          uuid         REFERENCES deals(id),
    conversation_id  uuid         REFERENCES conversations(id),
    contact_id       uuid         NOT NULL REFERENCES contacts(id),
    phone_number_id  text         NOT NULL,                          -- our business number the call is on
    direction        text         NOT NULL CHECK (direction IN ('USER_INITIATED','BUSINESS_INITIATED')),
    status           text         NOT NULL CHECK (status IN ('RINGING','ANSWERED','ENDED','MISSED','DECLINED','FAILED')),
    offer_sdp        text,                                           -- the customer's SDP offer, until answered
    answered_by      uuid         REFERENCES common.users(id),
    created_at       timestamptz  NOT NULL DEFAULT now(),
    answered_at      timestamptz,
    ended_at         timestamptz,
    duration_sec     int,
    error            text
);
CREATE INDEX IF NOT EXISTS ix_whatsapp_call_deal ON whatsapp_call(deal_id, created_at);
CREATE INDEX IF NOT EXISTS ix_whatsapp_call_ringing ON whatsapp_call(status) WHERE status = 'RINGING';

-- ===== Rows every tenant needs =====
-- The LEADS pipeline with stages NEW (position 1), CONTACTED (2), QUALIFIED (3), FOLLOW_UP (4),
-- and the lost reasons PRICE, NO_RESPONSE, BOUGHT_ELSEWHERE, NOT_ELIGIBLE, OTHER.
-- tenant_id is the placeholder __TENANT_ID__, which the deploy script replaces like __TENANT_SCHEMA__.

-- ===== ms-messaging job queue (copied from School ERP's 03_tenant_schema.sql) =====
CREATE TABLE IF NOT EXISTS __TENANT_SCHEMA__.job (
    job_id uuid NOT NULL,
    tenant_id character varying(100),
    job_type character varying(100) NOT NULL,
    idempotency_key character varying(200),
    status character varying(20) NOT NULL,
    attempts integer NOT NULL DEFAULT 0,
    max_attempts integer NOT NULL DEFAULT 5,
    payload jsonb,
    result jsonb,
    last_error text,
    progress_done integer,
    progress_total integer,
    locked_by character varying(255),
    locked_until timestamp(6) with time zone,
    run_after timestamp(6) with time zone NOT NULL,
    created_by character varying(255),
    created_at timestamp(6) with time zone NOT NULL,
    updated_at timestamp(6) with time zone NOT NULL,
    started_at timestamp(6) with time zone,
    finished_at timestamp(6) with time zone,
    CONSTRAINT job_pkey PRIMARY KEY (job_id),
    CONSTRAINT job_status_check CHECK (status IN ('QUEUED', 'RUNNING', 'DONE', 'DEAD', 'CANCELLED'))
);
CREATE INDEX IF NOT EXISTS idx_job_due ON __TENANT_SCHEMA__.job USING btree (status, run_after);
CREATE INDEX IF NOT EXISTS idx_job_type_created ON __TENANT_SCHEMA__.job USING btree (job_type, created_at DESC);
CREATE UNIQUE INDEX IF NOT EXISTS uq_job_idempotency ON __TENANT_SCHEMA__.job USING btree (job_type, idempotency_key) WHERE (idempotency_key IS NOT NULL);

-- ===== Rows every tenant needs (idempotent) =====
-- The first branch. The owner renames it in Settings; existing numbers, users and leads are placed here by the migration.
INSERT INTO __TENANT_SCHEMA__.branch (id, tenant_id, code, name)
VALUES ('22222222-0000-4000-8000-000000000001', '__TENANT_ID__', 'MAIN', 'Main branch')
ON CONFLICT (id) DO NOTHING;

INSERT INTO __TENANT_SCHEMA__.pipelines (id, tenant_id, code, name)
VALUES ('11111111-0000-4000-8000-000000000001', '__TENANT_ID__', 'LEADS', 'Leads')
ON CONFLICT (code) DO NOTHING;

INSERT INTO __TENANT_SCHEMA__.pipeline_stages (id, tenant_id, pipeline_id, code, name, position)
SELECT v.id::uuid, '__TENANT_ID__', p.id, v.code, v.name, v.pos
FROM __TENANT_SCHEMA__.pipelines p
JOIN (VALUES
    ('11111111-0000-4000-8000-000000000101', 'NEW',        'New',        1),
    ('11111111-0000-4000-8000-000000000102', 'CONTACTED',  'Contacted',  2),
    ('11111111-0000-4000-8000-000000000103', 'QUALIFIED',  'Qualified',  3),
    ('11111111-0000-4000-8000-000000000104', 'FOLLOW_UP',  'Follow up',  4)
) AS v(id, code, name, pos) ON true
WHERE p.code = 'LEADS'
ON CONFLICT (pipeline_id, code) DO NOTHING;

INSERT INTO __TENANT_SCHEMA__.lost_reason (code, tenant_id, label, active) VALUES
    ('PRICE',           '__TENANT_ID__', 'Price too high',    true),
    ('NO_RESPONSE',     '__TENANT_ID__', 'No response',       true),
    ('BOUGHT_ELSEWHERE','__TENANT_ID__', 'Bought elsewhere',  true),
    ('NOT_ELIGIBLE',    '__TENANT_ID__', 'Not eligible',      true),
    ('OTHER',           '__TENANT_ID__', 'Other',             true)
ON CONFLICT (code) DO NOTHING;

-- ===== channel settings: the tenant's WhatsApp business numbers (not tied to a branch) and the change log =====
CREATE TABLE whatsapp_config (
    id                  uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    phone_number_id     text        NOT NULL UNIQUE CHECK (phone_number_id ~ '^[0-9]+$'),
    label               text,                                          -- a name for people, e.g. 'Front desk'
    is_default          boolean     NOT NULL DEFAULT false,            -- the tenant's default number (one at most)
    waba_id             text        NOT NULL CHECK (waba_id ~ '^[0-9]+$'),
    access_token_enc    text        NOT NULL,
    display_phone       text,
    verified_name       text,
    registered_at       timestamptz,
    subscribed_apps_at  timestamptz,
    last_check_at       timestamptz,
    last_check_ok       boolean,
    last_error          jsonb,
    updated_by          uuid        NOT NULL,
    updated_at          timestamptz NOT NULL DEFAULT now()
);

-- Who changed which setting. Field names and outcomes only, never values.
CREATE UNIQUE INDEX ux_whatsapp_config_default ON whatsapp_config((true)) WHERE is_default;

-- Embedded Signup (docs/plans/23-whatsapp-embedded-signup.md, §3): how each token came, and its expiry and disconnect facts.
-- token_source MANUAL = typed in Settings (the tenant's own app); EMBEDDED = from the platform app's code exchange.
ALTER TABLE whatsapp_config ADD COLUMN IF NOT EXISTS business_id text;
ALTER TABLE whatsapp_config ADD COLUMN IF NOT EXISTS token_source text NOT NULL DEFAULT 'MANUAL';
ALTER TABLE whatsapp_config DROP CONSTRAINT IF EXISTS whatsapp_config_token_source_check;
ALTER TABLE whatsapp_config ADD CONSTRAINT whatsapp_config_token_source_check CHECK (token_source IN ('MANUAL','EMBEDDED'));
ALTER TABLE whatsapp_config ADD COLUMN IF NOT EXISTS token_expires_at timestamptz;   -- null: does not expire, or not known
ALTER TABLE whatsapp_config ADD COLUMN IF NOT EXISTS token_checked_at timestamptz;
ALTER TABLE whatsapp_config ADD COLUMN IF NOT EXISTS disconnected_at timestamptz;
ALTER TABLE whatsapp_config ADD COLUMN IF NOT EXISTS disconnect_reason text;

-- One Embedded Signup attempt. Holds only a hash of the state, never the state, the code, the PIN or a token.
CREATE TABLE IF NOT EXISTS embedded_signup_session (
    id               uuid        PRIMARY KEY DEFAULT gen_random_uuid(),
    state_hash       text        NOT NULL UNIQUE,     -- SHA-256 of the state handed to the browser
    created_by       uuid        NOT NULL,            -- the admin (no foreign key, like whatsapp_config.updated_by)
    created_at       timestamptz NOT NULL DEFAULT now(),
    expires_at       timestamptz NOT NULL,            -- created_at + 10 minutes
    used_at          timestamptz,                     -- set once, by complete
    outcome          text CHECK (outcome IN ('CONNECTED','SAVED_WITH_ERROR','REFUSED','CANCELLED','ERROR','EXPIRED')),
    waba_id          text,
    phone_number_id  text,
    meta_session_id  text,                            -- Meta's session_id from an ERROR event, for support
    last_step        text,                            -- CANCEL's current_step, or our failing step
    error            jsonb                            -- {step, code, subcode, fbtraceId, message}; never a token or code
);
-- Coexistence (docs/plans/29-whatsapp-coexistence.md, §3): a sign-up mode chosen by the admin, and the number kept on the
-- WhatsApp Business app. The mode is read from this row at complete; the browser's word is not trusted for it.
ALTER TABLE embedded_signup_session ADD COLUMN IF NOT EXISTS mode text NOT NULL DEFAULT 'STANDARD';
ALTER TABLE embedded_signup_session DROP CONSTRAINT IF EXISTS embedded_signup_session_mode_check;
ALTER TABLE embedded_signup_session ADD CONSTRAINT embedded_signup_session_mode_check CHECK (mode IN ('STANDARD','COEXISTENCE'));
ALTER TABLE whatsapp_config ADD COLUMN IF NOT EXISTS coexistence boolean NOT NULL DEFAULT false;   -- the number stays on the WhatsApp Business app
ALTER TABLE whatsapp_config ADD COLUMN IF NOT EXISTS onboarded_at timestamptz;                    -- start of the 24-hour sync window

-- The one-time history and contacts sync of a coexistence number (plan 29, §3). One row per number and kind; state moves
-- NOT_ASKED -> ASKED -> DONE | DECLINED | EXPIRED. ASKED is also what a timed-out call leaves, since Meta may have taken it.
CREATE TABLE IF NOT EXISTS phone_sync (
    phone_number_id  text        NOT NULL,
    kind             text        NOT NULL CHECK (kind IN ('CONTACTS','HISTORY')),
    state            text        NOT NULL DEFAULT 'NOT_ASKED' CHECK (state IN ('NOT_ASKED','ASKED','RECEIVING','DONE','DECLINED','EXPIRED')),
    request_id       text,
    progress         int         CHECK (progress IS NULL OR progress BETWEEN 0 AND 100),
    asked_by         uuid,
    asked_at         timestamptz,
    done_at          timestamptz,
    last_error       jsonb,
    PRIMARY KEY (phone_number_id, kind)
);
ALTER TABLE messages DROP CONSTRAINT IF EXISTS messages_sender_type_check;
ALTER TABLE messages ADD CONSTRAINT messages_sender_type_check CHECK (sender_type IN ('customer','agent','bot','phone_app'));
ALTER TABLE messages ADD COLUMN IF NOT EXISTS edited_at timestamptz;
ALTER TABLE messages ADD COLUMN IF NOT EXISTS deleted_at timestamptz;

-- The past 1:1 chats of a coexistence number (plan 29, §3): kept apart from conversations, so they open no lead and no window.
CREATE TABLE IF NOT EXISTS wa_history_message (
    id               uuid        PRIMARY KEY DEFAULT gen_random_uuid(),
    contact_id       uuid        NOT NULL REFERENCES contacts(id),
    phone_number_id  text        NOT NULL,
    message_id       text        NOT NULL UNIQUE,
    direction        text        NOT NULL CHECK (direction IN ('in','out')),
    sent_at          timestamptz NOT NULL,
    content_type     text        NOT NULL DEFAULT 'text',
    content_text     text,
    media_id         text,
    deleted_at       timestamptz,
    edited_at        timestamptz,
    created_at       timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS ix_wa_history_contact ON wa_history_message (contact_id, sent_at);
-- Who answers first on a number (plan 29, §5): Lead Desk (the default) or the phone app
ALTER TABLE whatsapp_config ADD COLUMN IF NOT EXISTS answers_first text NOT NULL DEFAULT 'LEAD_DESK';
ALTER TABLE whatsapp_config DROP CONSTRAINT IF EXISTS whatsapp_config_answers_first_check;
ALTER TABLE whatsapp_config ADD CONSTRAINT whatsapp_config_answers_first_check CHECK (answers_first IN ('LEAD_DESK','PHONE_APP'));
-- Where a contact came from when it is not a message from a customer (plan 29, §6): the phone's address book
ALTER TABLE contacts ADD COLUMN IF NOT EXISTS origin text
    CONSTRAINT contacts_origin_check CHECK (origin IS NULL OR origin IN ('PHONE_CONTACTS'));


CREATE TABLE settings_audit (
    id          bigserial   PRIMARY KEY,
    area        text        NOT NULL,
    action      text        NOT NULL,
    fields      text[]      NOT NULL DEFAULT '{}',
    outcome     text        NOT NULL,
    changed_by  uuid        NOT NULL,
    changed_at  timestamptz NOT NULL DEFAULT now()
);

-- ===== channel settings: the tenant's Meta app values and Exotel URL secret, encrypted (docs/plans/09-channel-settings.md, 18-second-tenant.md) =====
-- The public webhooks read these for every tenant before they know whose event it is, so each tenant's secrets sit in its own schema.
CREATE TABLE channel_secret (
    provider       text        NOT NULL CHECK (provider IN ('WHATSAPP','EXOTEL')),
    name           text        NOT NULL CHECK (name IN ('app_id','app_secret','verify_token','url_secret')),
    value_enc      text        NOT NULL,   -- "v1:<iv>:<ciphertext+tag>" (AES-256-GCM, CRM_ENCRYPTION_KEY)
    previous_enc   text,                   -- the value before the last rotation, still accepted until previous_until
    previous_until timestamptz,
    updated_by     uuid        NOT NULL,
    updated_at     timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (provider, name)
);

-- ===== tenant settings that are not secrets: the WhatsApp Billing tab's two switches (docs/plans/18-second-tenant.md, B2)
-- and whether leads can be Buy leads (lead_buy_enabled, docs/plans/22-buy-switch.md; no row = on), and the languages of the booking messages
-- (window_message_languages, codes with commas, WindowMessages; no row = en,hi,ne), and the kind of business with the word for the
-- people booked (business_type, booking_word, docs/plans/40-business-type.md; no row = hospital and doctor); and how many
-- WhatsApp numbers the tenant may have (whatsapp_number_limit, docs/plans/10-multiple-numbers.md; no row = 15), and how many
-- ExoPhones (exophone_limit; no row = 10) =====
-- Each tenant chooses its own, so they sit in its schema. The service's public address is not here: it is one value for the
-- whole platform, in common.platform_setting.
CREATE TABLE tenant_setting (
    name        text        PRIMARY KEY CHECK (name IN ('billing_template_outside_window', 'billing_spend_alert', 'lead_buy_enabled', 'brand_logo_key', 'window_message_languages',
                                                             'business_type', 'booking_word', 'whatsapp_number_limit', 'exophone_limit',
                                                             'ai_booking_enabled')),
    value       text        NOT NULL,
    updated_by  uuid        NOT NULL,
    updated_at  timestamptz NOT NULL DEFAULT now()
);

-- ===== which WhatsApp template a system message uses (docs/plans/18-second-tenant.md, B4) =====
-- A tenant's templates have the names it gave them in its own WhatsApp account, so the name each system message uses is the
-- tenant's. The booking purposes have no default: with no row, those messages go out only as plain text inside the
-- 24-hour window. The other purposes with no row use crm.password-recovery.template or the built-in name.
CREATE TABLE template_binding (
    purpose        text        PRIMARY KEY CHECK (purpose IN ('BOOKING_CONFIRMATION', 'BOOKING_RESCHEDULED', 'BOOKING_REMINDER',
                                                              'BOOKING_CANCELLED', 'PASSWORD_RECOVERY', 'CALL_CONSENT_HI', 'MISSED_CALL_CALLBACK')),
    template_name  text        NOT NULL CHECK (template_name ~ '^[a-z0-9_]+$' AND char_length(template_name) <= 512),
    updated_by     uuid        NOT NULL,
    updated_at     timestamptz NOT NULL DEFAULT now()
);

-- ===== the booking messages sent as plain text inside the customer's 24-hour window, in the tenant's own words =====
-- Settings, WhatsApp, Templates. One wording per language: a customer gets the one of contacts.language, English when that is
-- blank or not among the tenant's window_message_languages. A purpose and language with no row use the built-in wording (WindowMessages). Placeholders in braces:
-- {name}, {doctor}, {business}, {when}, {ref}. Outside the window only the approved template is sent (template_binding).
CREATE TABLE window_message (
    purpose     text        NOT NULL CHECK (purpose IN ('CONFIRMATION', 'RESCHEDULED', 'REMINDER', 'CANCELLED')),
    body        text        NOT NULL CHECK (char_length(body) BETWEEN 1 AND 1024),
    updated_by  uuid        NOT NULL,
    updated_at  timestamptz NOT NULL DEFAULT now(),
    language    text        NOT NULL DEFAULT 'en' CHECK (language ~ '^[a-z]{2}$'),   -- which ones: WindowMessages.LANGUAGES
    PRIMARY KEY (purpose, language)
);

-- ===== channel settings: the tenant's Exotel ExoPhones (not tied to a branch; the URL secret is in channel_secret above) =====
CREATE TABLE exotel_config (
    id                                  uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    exophone                            text        NOT NULL UNIQUE CHECK (exophone ~ '^\+[0-9]{8,15}$'),
    label                               text,
    whatsapp_phone_number_id            text        REFERENCES whatsapp_config(phone_number_id) ON DELETE SET NULL,   -- the number a missed-call template goes from
    updated_by  uuid        NOT NULL,
    updated_at  timestamptz NOT NULL DEFAULT now()
);

-- ===== who changed which user, and when (no passwords): the tenant's own log (docs/plans/18-second-tenant.md, S6).
-- Before release 2.3 this was common.user_audit; release-2.3/2026-12-18-user-audit-tenant-schema.sql copies the rows. =====
CREATE TABLE user_audit (
    id          uuid         PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id   varchar(100) NOT NULL,
    actor_id    uuid,
    target_id   uuid         NOT NULL,
    action      text         NOT NULL CHECK (action IN ('CREATED','RESET','DEACTIVATED','REACTIVATED','ROLE_CHANGED','PASSWORD_CHANGED','DETAILS_CHANGED','PASSWORD_RECOVERED')),
    created_at  timestamptz  NOT NULL DEFAULT now()
);
CREATE INDEX ix_user_audit_target ON user_audit(target_id, created_at);

-- ===== booking: doctors, their weekly hours and time off =====
CREATE TABLE IF NOT EXISTS doctor (
    id            uuid         PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id     varchar(100) NOT NULL,
    name          text         NOT NULL,          -- "Dr Anjali Mehta"
    speciality    text         NOT NULL,          -- its code (lowercase, hyphens: "General physician" -> general-physician) is a PRODUCT skill code: the flow and the bot offer it for that product
    languages     text[]       NOT NULL DEFAULT '{}',
    slot_minutes  int          NOT NULL DEFAULT 15 CHECK (slot_minutes BETWEEN 5 AND 120),
    fee           numeric(12,2),
    active        boolean      NOT NULL DEFAULT true,
    user_id       uuid         REFERENCES common.users(id),   -- later: a doctor who signs in
    created_at    timestamptz  NOT NULL DEFAULT now(),
    branch_id     uuid         NOT NULL REFERENCES branch(id),  -- the one branch the doctor works at (README terms); lists and the flow filter by it
    deleted_at    timestamptz                                   -- set when a manager deletes the doctor (soft delete: appointments keep their doctor)
);
CREATE INDEX IF NOT EXISTS ix_doctor_branch ON doctor(branch_id);

CREATE TABLE IF NOT EXISTS doctor_schedule (       -- weekly hours; several blocks a day allowed (morning, evening)
    id            uuid         PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id     varchar(100) NOT NULL,
    doctor_id     uuid         NOT NULL REFERENCES doctor(id) ON DELETE CASCADE,
    day_of_week   int          NOT NULL CHECK (day_of_week BETWEEN 1 AND 7),   -- 1 = Monday (ISO)
    start_time    time         NOT NULL,
    end_time      time         NOT NULL CHECK (end_time > start_time)
);
CREATE INDEX IF NOT EXISTS ix_doctor_schedule_doctor ON doctor_schedule(doctor_id, day_of_week);

CREATE TABLE IF NOT EXISTS doctor_time_off (
    id            uuid         PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id     varchar(100) NOT NULL,
    doctor_id     uuid         NOT NULL REFERENCES doctor(id) ON DELETE CASCADE,
    starts_at     timestamptz  NOT NULL,
    ends_at       timestamptz  NOT NULL CHECK (ends_at > starts_at),
    reason        text
);
CREATE INDEX IF NOT EXISTS ix_doctor_time_off_doctor ON doctor_time_off(doctor_id, starts_at);

-- ===== booking: appointments =====
CREATE TABLE IF NOT EXISTS appointment (
    id                  uuid         PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id           varchar(100) NOT NULL,
    deal_id             uuid         NOT NULL REFERENCES deals(id),
    contact_id          uuid         NOT NULL REFERENCES contacts(id),
    doctor_id           uuid         NOT NULL REFERENCES doctor(id),
    start_at            timestamptz  NOT NULL,
    end_at              timestamptz  NOT NULL CHECK (end_at > start_at),
    status              text         NOT NULL
        CHECK (status IN ('HELD','BOOKED','CONFIRMED','CANCELLED','COMPLETED','NO_SHOW')),
    source              text         NOT NULL CHECK (source IN ('BOT','REP','MANAGER')),
    reason              text,                     -- optional, short; see the privacy section of the plan
    hold_expires_at     timestamptz,              -- HELD only: the bot offered this slot
    booked_by           uuid         REFERENCES common.users(id),   -- NULL when the bot booked
    cancel_reason       text,
    rescheduled_from    uuid         REFERENCES appointment(id),
    reminder_24h_at     timestamptz,              -- when sent; NULL = not yet (makes the reminder job idempotent)
    reminder_2h_at      timestamptz,
    version             int          NOT NULL DEFAULT 1,
    created_at          timestamptz  NOT NULL DEFAULT now(),
    updated_at          timestamptz  NOT NULL DEFAULT now(),
    -- The double-booking guard: no two live appointments of one doctor overlap
    EXCLUDE USING gist (doctor_id WITH =, tstzrange(start_at, end_at) WITH &&)
        WHERE (status IN ('HELD','BOOKED','CONFIRMED'))
);
CREATE INDEX IF NOT EXISTS ix_appointment_day    ON appointment (doctor_id, start_at);
CREATE INDEX IF NOT EXISTS ix_appointment_deal   ON appointment (deal_id);
CREATE INDEX IF NOT EXISTS ix_appointment_remind ON appointment (start_at) WHERE status IN ('BOOKED','CONFIRMED');

CREATE TABLE IF NOT EXISTS appointment_event (     -- every change, for the lead thread and audits
    id              uuid         PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id       varchar(100) NOT NULL,
    appointment_id  uuid         NOT NULL REFERENCES appointment(id),
    type            text         NOT NULL,        -- BOOKED, CONFIRMED, RESCHEDULED, CANCELLED, COMPLETED, NO_SHOW,
                                                  -- REMINDER_SENT, REMINDER_FAILED, NOTIFY_FAILED
    by_user         uuid         REFERENCES common.users(id),   -- NULL = customer or system
    note            text,
    created_at      timestamptz  NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS ix_appointment_event_appt ON appointment_event(appointment_id, created_at);

-- ===== routing: which doctors' appointments a rep takes (migration 2026-12-07-rep-doctors.sql) =====
CREATE TABLE IF NOT EXISTS rep_doctor (
    user_id    uuid         NOT NULL REFERENCES common.users(id),
    doctor_id  uuid         NOT NULL REFERENCES doctor(id) ON DELETE CASCADE,
    tenant_id  varchar(100) NOT NULL,
    PRIMARY KEY (user_id, doctor_id)
);
CREATE INDEX IF NOT EXISTS ix_rep_doctor_doctor ON rep_doctor(doctor_id);

-- ===== the lead's doctor, asked by the bot (migration 2026-12-08-lead-doctor.sql) =====
ALTER TABLE deals ADD COLUMN IF NOT EXISTS doctor_id uuid REFERENCES doctor(id);
CREATE INDEX IF NOT EXISTS ix_deals_doctor ON deals(doctor_id) WHERE doctor_id IS NOT NULL;

-- ===== WhatsApp message templates (migration 2026-12-09-whatsapp-templates.sql; docs/plans/14-whatsapp-templates.md) =====
CREATE TABLE IF NOT EXISTS whatsapp_template (
    id               uuid         PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id        varchar(100) NOT NULL,
    waba_id          text         NOT NULL,
    meta_id          text,
    name             text         NOT NULL CHECK (name ~ '^[a-z0-9_]+$' AND char_length(name) <= 512),
    language         text         NOT NULL DEFAULT 'en' CHECK (language IN ('en', 'hi')),
    category         text         NOT NULL DEFAULT 'UTILITY' CHECK (category IN ('UTILITY','MARKETING','AUTHENTICATION')),
    header_text      text         CHECK (char_length(header_text) <= 60),
    body             text         NOT NULL CHECK (char_length(body) BETWEEN 1 AND 1024),
    footer_text      text         CHECK (char_length(footer_text) <= 60),
    variables        jsonb        NOT NULL DEFAULT '[]',
    status           text         NOT NULL DEFAULT 'DRAFT'
                     CHECK (status IN ('DRAFT','PENDING','APPROVED','REJECTED','PAUSED','DISABLED')),
    rejected_reason  text,
    enabled          boolean      NOT NULL DEFAULT true,
    synced_at        timestamptz,
    created_by       uuid         REFERENCES common.users(id),
    created_at       timestamptz  NOT NULL DEFAULT now(),
    updated_at       timestamptz  NOT NULL DEFAULT now(),
    UNIQUE (waba_id, name, language)
);
CREATE UNIQUE INDEX IF NOT EXISTS ux_whatsapp_template_meta ON whatsapp_template(meta_id) WHERE meta_id IS NOT NULL;
-- Quick-reply buttons, up to 3 texts (plan 14, consent template). Existing databases get the column from this line.
ALTER TABLE whatsapp_template ADD COLUMN IF NOT EXISTS buttons jsonb NOT NULL DEFAULT '[]';
-- Asks for WhatsApp call permission (Meta's call_permission_request component, plan 11); no quick-reply buttons then
ALTER TABLE whatsapp_template ADD COLUMN IF NOT EXISTS call_permission boolean NOT NULL DEFAULT false;
-- (migration release-2.7/2026-12-28-template-header-image.sql)
-- Header format (plan 14, image header; plan 28, video header): TEXT uses header_text (or none when it is NULL); IMAGE sends a
-- picture and VIDEO an MP4, both kept in whatsapp_template_image. Meta's own sample (its upload handle) is only needed at submit.
ALTER TABLE whatsapp_template ADD COLUMN IF NOT EXISTS header_format text NOT NULL DEFAULT 'TEXT'
    CHECK (header_format IN ('TEXT', 'IMAGE', 'VIDEO'));
ALTER TABLE whatsapp_template DROP CONSTRAINT IF EXISTS whatsapp_template_header_format_check;
ALTER TABLE whatsapp_template ADD CONSTRAINT whatsapp_template_header_format_check CHECK (header_format IN ('TEXT', 'IMAGE', 'VIDEO'));
-- An Authentication template's extras (plan 14): securityNote, expiryMinutes, otpType (COPY_CODE or ONE_TAP), buttonText,
-- packageName and signatureHash (ONE_TAP). NULL for Utility and Marketing. Existing databases get it from this line.
ALTER TABLE whatsapp_template ADD COLUMN IF NOT EXISTS auth_options jsonb;
-- The link button (16-flows.md): {"text", "url"} for one URL button; NULL when there is none. Not combined with buttons.
ALTER TABLE whatsapp_template ADD COLUMN IF NOT EXISTS url_button jsonb;
ALTER TABLE whatsapp_template ADD COLUMN IF NOT EXISTS phone_button jsonb;
-- The file of an IMAGE or VIDEO header, one per template (JPG or PNG at most 5 MB; MP4 at most 16 MB)
CREATE TABLE IF NOT EXISTS whatsapp_template_image (
    template_id   uuid        PRIMARY KEY REFERENCES whatsapp_template(id) ON DELETE CASCADE,
    content_type  text        NOT NULL CHECK (content_type IN ('image/jpeg', 'image/png', 'video/mp4')),
    file_name     text        NOT NULL CHECK (char_length(file_name) <= 200),
    bytes         bytea       NOT NULL CHECK (octet_length(bytes) BETWEEN 1 AND 16777216),
    sha256        text        NOT NULL,
    uploaded_by   uuid        REFERENCES common.users(id),
    uploaded_at   timestamptz NOT NULL DEFAULT now()
);
-- Meta's media id for a picture on one sending number. Meta keeps uploaded media for 30 days, so an id older than 25 days
-- is uploaded again before a send.
CREATE TABLE IF NOT EXISTS whatsapp_media_upload (
    phone_number_id text        NOT NULL,
    sha256          text        NOT NULL,
    media_id        text        NOT NULL,
    uploaded_at     timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (phone_number_id, sha256)
);

-- ===== campaign: broadcasts and opt-out (migration release-2.1/2026-12-11-broadcasts.sql; docs/plans/17-broadcasts.md) =====
-- STOP / बंद from the customer; NULL = may receive broadcasts. START clears it.
ALTER TABLE contacts ADD COLUMN IF NOT EXISTS opted_out_at timestamptz;

CREATE TABLE IF NOT EXISTS broadcast (
    id                 uuid         PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id          varchar(100) NOT NULL,
    name               text         NOT NULL CHECK (char_length(name) BETWEEN 1 AND 120),
    template_id        uuid         REFERENCES whatsapp_template(id) ON DELETE SET NULL,  -- NULL only if the template was deleted
    phone_number_id    text         NOT NULL,              -- the number it goes from (plan 10)
    audience           jsonb        NOT NULL DEFAULT '{}', -- the step-2 filters, kept for the record
    status             text         NOT NULL DEFAULT 'draft'
        CHECK (status IN ('draft','scheduled','sending','paused','sent','failed','cancelled')),
    scheduled_at       timestamptz,
    started_at         timestamptz,
    finished_at        timestamptz,
    paused_reason      text,
    total_recipients   int          NOT NULL DEFAULT 0,    -- set when the recipient rows are created
    created_by         uuid         NOT NULL REFERENCES common.users(id),
    created_at         timestamptz  NOT NULL DEFAULT now(),
    updated_at         timestamptz  NOT NULL DEFAULT now()
);
-- One broadcast sending per tenant at a time
CREATE UNIQUE INDEX IF NOT EXISTS ux_broadcast_one_sending ON broadcast(tenant_id) WHERE status = 'sending';
CREATE INDEX IF NOT EXISTS ix_broadcast_created ON broadcast(created_at DESC);

CREATE TABLE IF NOT EXISTS broadcast_recipient (
    id               uuid         PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id        varchar(100) NOT NULL,
    broadcast_id     uuid         NOT NULL REFERENCES broadcast(id) ON DELETE CASCADE,
    contact_id       uuid         NOT NULL REFERENCES contacts(id),
    phone            text         NOT NULL,                 -- E.164 at send time
    params           jsonb        NOT NULL DEFAULT '[]',    -- frozen {{1}}, {{2}} ... values
    status           text         NOT NULL DEFAULT 'pending'
        CHECK (status IN ('pending','sent','delivered','read','replied','failed')),
    message_id       text         UNIQUE,                   -- Meta's wamid
    error_code       int,
    error_title      text,
    sent_at          timestamptz,
    delivered_at     timestamptz,
    read_at          timestamptz,
    replied_at       timestamptz,
    deal_id          uuid         REFERENCES deals(id),     -- the lead the reply opened or reused
    created_at       timestamptz  NOT NULL DEFAULT now(),
    UNIQUE (broadcast_id, contact_id)
);
CREATE INDEX IF NOT EXISTS ix_broadcast_recipient_status  ON broadcast_recipient(broadcast_id, status);
CREATE INDEX IF NOT EXISTS ix_broadcast_recipient_contact ON broadcast_recipient(contact_id, created_at DESC);

-- (migration release-2.7/2026-12-29-broadcast-status-wait.sql; docs/plans/17-broadcasts.md)
-- A Meta status (delivered, read, failed) can arrive before the send job has written Meta's message id on the recipient
-- row. It waits here until the id is written. The in-flight index finds rows claimed for sending without Meta's id yet.
CREATE TABLE IF NOT EXISTS broadcast_status_wait (
    id           uuid         PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id    varchar(100) NOT NULL,
    message_id   text         NOT NULL,                 -- Meta's wamid, not on any recipient row yet
    status       text         NOT NULL CHECK (status IN ('delivered','read','failed')),
    error_code   int,
    error_title  text,
    happened_at  timestamptz  NOT NULL,                 -- Meta's time for the status
    created_at   timestamptz  NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS ix_broadcast_status_wait_message ON broadcast_status_wait(message_id);
CREATE INDEX IF NOT EXISTS ix_broadcast_status_wait_created ON broadcast_status_wait(created_at);
CREATE INDEX IF NOT EXISTS ix_broadcast_recipient_in_flight ON broadcast_recipient(sent_at)
    WHERE status = 'pending' AND message_id IS NULL;

-- (migration release-2.11/2026-12-13-broadcast-upload.sql; docs/plans/26-broadcast-upload.md, phase 2)
-- A broadcast's audience is its filters (the default) or a list the admin uploaded.
ALTER TABLE broadcast ADD COLUMN IF NOT EXISTS audience_kind text NOT NULL DEFAULT 'filters'
    CONSTRAINT broadcast_audience_kind_check CHECK (audience_kind IN ('filters', 'upload'));

-- An uploaded file, kept as its rows only (the bytes are not stored). Unattached uploads are purged after 24 hours.
CREATE TABLE IF NOT EXISTS broadcast_upload (
    id                   uuid         PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id            varchar(100) NOT NULL,
    broadcast_id         uuid         REFERENCES broadcast(id) ON DELETE CASCADE,   -- NULL until a draft takes it
    file_name            text         NOT NULL CHECK (char_length(file_name) BETWEEN 1 AND 200),
    sheet_name           text,
    columns              jsonb        NOT NULL,            -- [{"key": "0", "header": "Name"}, ...] as read
    has_header           boolean      NOT NULL,
    phone_column         int          CHECK (phone_column >= 0),   -- zero-based index into columns; NULL when none was found
    name_column          int          CHECK (name_column >= 0),
    branch_id            uuid         NOT NULL REFERENCES branch(id),  -- where new contacts and their conversations go
    consent_confirmed_by uuid         REFERENCES common.users(id),     -- who ticked "These people agreed"
    consent_confirmed_at timestamptz,
    consent_source       text         CHECK (char_length(consent_source) BETWEEN 1 AND 300),  -- what they wrote: "Camp form, 8 Dec"
    row_count            int          NOT NULL CHECK (row_count >= 0),
    uploaded_by          uuid         NOT NULL REFERENCES common.users(id),
    created_at           timestamptz  NOT NULL DEFAULT now(),
    CONSTRAINT broadcast_upload_consent_check CHECK (
        (consent_confirmed_at IS NULL) = (consent_confirmed_by IS NULL)
        AND (consent_confirmed_at IS NULL OR consent_source IS NOT NULL))
);
CREATE INDEX IF NOT EXISTS ix_broadcast_upload_broadcast ON broadcast_upload(broadcast_id);
CREATE INDEX IF NOT EXISTS ix_broadcast_upload_unattached ON broadcast_upload(created_at) WHERE broadcast_id IS NULL;

-- One row per data row of the file. The file-level state only (ready, invalid, duplicate): whether a number is opted out,
-- known or recently sent is read from contacts on each use, so it is never stale. cells holds every column as text.
CREATE TABLE IF NOT EXISTS broadcast_upload_row (
    upload_id   uuid    NOT NULL REFERENCES broadcast_upload(id) ON DELETE CASCADE,
    row_no      int     NOT NULL,                        -- the row in the file, for "row 14: not a phone number"
    raw_phone   text    NOT NULL DEFAULT '',
    phone       text,                                    -- E.164 when usable
    name        text    NOT NULL DEFAULT '',
    cells       jsonb   NOT NULL DEFAULT '[]',
    state       text    NOT NULL CHECK (state IN ('READY', 'INVALID', 'DUPLICATE')),
    reason      text    NOT NULL DEFAULT 'NONE'
        CHECK (reason IN ('NONE', 'NO_PHONE', 'NOT_A_PHONE', 'SHORTENED_BY_SPREADSHEET', 'REPEATED')),
    PRIMARY KEY (upload_id, row_no)
);

-- Phase 3 (plan 26): the consent source a contact was stamped with from an uploaded list, and one draft per upload.
ALTER TABLE contacts ADD COLUMN IF NOT EXISTS consent_source text
    CONSTRAINT contacts_consent_source_check CHECK (consent_source IS NULL OR char_length(consent_source) BETWEEN 1 AND 300);
CREATE UNIQUE INDEX IF NOT EXISTS ux_broadcast_upload_broadcast ON broadcast_upload(broadcast_id) WHERE broadcast_id IS NOT NULL;

-- Phase 5 (plan 26): the file columns that fill a template's variables on a broadcast from an uploaded list, as
-- {"2": 1} = {{2}} takes the upload's column index 1. NULL when no variable comes from the file.
ALTER TABLE broadcast ADD COLUMN IF NOT EXISTS file_variables jsonb
    CONSTRAINT broadcast_file_variables_check CHECK (file_variables IS NULL OR jsonb_typeof(file_variables) = 'object');

-- Template variables (plan 27): the tenant's own values for {{n}}. One row per source that has an admin setting:
-- "CUSTOM:<key>" is a value the admin names (a website, an emergency line), BUSINESS_NAME an override of the business
-- name, and any other source a fallback text used when the lead has no value. A missing row means the default in code.
CREATE TABLE IF NOT EXISTS template_variable (
    source     text         PRIMARY KEY CONSTRAINT template_variable_source_check
                            CHECK (source ~ '^(CUSTOM:[a-z0-9_]{1,40}|[A-Z_]{2,40})$'),
    label      text         CONSTRAINT template_variable_label_check CHECK (char_length(label) BETWEEN 1 AND 60),
    value      text         CONSTRAINT template_variable_value_check CHECK (char_length(value) <= 200),
    fallback   text         CONSTRAINT template_variable_fallback_check CHECK (char_length(fallback) <= 60),
    updated_at timestamptz  NOT NULL DEFAULT now(),
    CONSTRAINT template_variable_custom_label_check CHECK (source NOT LIKE 'CUSTOM:%' OR label IS NOT NULL)
);

-- ===== AI agents (docs/plans/21-ai-agents.md) =====
-- The tenant's AI setup: at most one row, with its own provider key. A NULL text means the built-in wording in code.
CREATE TABLE IF NOT EXISTS ai_config (
    tenant_id            varchar(100) PRIMARY KEY,
    provider             text         NOT NULL CONSTRAINT ai_config_provider_check
                         CHECK (provider IN ('BEDROCK', 'ANTHROPIC', 'OPENAI', 'GEMINI', 'OPENAI_COMPATIBLE')),
    base_url             text,                                -- OPENAI: optional (the India endpoint); OPENAI_COMPATIBLE: required; else NULL
    model                text         NOT NULL,
    effort               text         NOT NULL DEFAULT 'low' CONSTRAINT ai_config_effort_check CHECK (effort IN ('low', 'medium', 'high')),
    api_key_enc          text         NOT NULL,               -- "v1:<iv>:<ciphertext+tag>" (CRM_ENCRYPTION_KEY), never returned
    india_confirmed_by   uuid,                                -- the admin who confirmed that this route processes in India
    india_confirmed_at   timestamptz,                         -- NULL = no patient message may be sent; a changed route clears it
    business_context     text         CONSTRAINT ai_config_context_check CHECK (char_length(business_context) <= 8000),
    disclosure_text_en   text         CONSTRAINT ai_config_disclosure_en_check CHECK (char_length(disclosure_text_en) <= 500),
    disclosure_text_hi   text         CONSTRAINT ai_config_disclosure_hi_check CHECK (char_length(disclosure_text_hi) <= 500),
    emergency_text_en    text         CONSTRAINT ai_config_emergency_en_check CHECK (char_length(emergency_text_en) <= 500),
    emergency_text_hi    text         CONSTRAINT ai_config_emergency_hi_check CHECK (char_length(emergency_text_hi) <= 500),
    enabled              boolean      NOT NULL DEFAULT false, -- the agent may see patients' messages: drafts for reps; needs india_confirmed_at
    auto_reply           boolean      NOT NULL DEFAULT false, -- phase 4
    max_replies_per_lead int          NOT NULL DEFAULT 3 CONSTRAINT ai_config_max_replies_check CHECK (max_replies_per_lead BETWEEN 1 AND 10),
    daily_token_cap      int          CONSTRAINT ai_config_token_cap_check CHECK (daily_token_cap IS NULL OR daily_token_cap > 0),
    updated_by           uuid         NOT NULL,
    updated_at           timestamptz  NOT NULL DEFAULT now(),
    -- the fixed texts by language: {"ne": {"disclosure": "...", "emergency": "...", "handover": "..."}}, codes of WindowMessages.LANGUAGES; "en" and "hi" hold only handover
    more_texts           jsonb        NOT NULL DEFAULT '{}'::jsonb CONSTRAINT ai_config_more_texts_check CHECK (jsonb_typeof(more_texts) = 'object')
);

-- One row per model call: counts only, never a message, a name or a phone number
CREATE TABLE IF NOT EXISTS ai_usage_log (
    id                  bigserial    PRIMARY KEY,
    mode                text         NOT NULL CONSTRAINT ai_usage_log_mode_check
                        CHECK (mode IN ('TEST_KEY', 'PLAYGROUND', 'DRAFT', 'AUTO_REPLY', 'FLOW_STEP')),
    outcome             text         NOT NULL CONSTRAINT ai_usage_log_outcome_check
                        CHECK (outcome IN ('REPLIED', 'HANDOFF', 'EMERGENCY', 'REFUSED', 'UNUSABLE', 'STALE', 'ERROR')),
    provider            text         NOT NULL,
    model               text         NOT NULL,
    deal_id             uuid,                                 -- no foreign key: the numbers outlive the lead
    user_id             uuid,                                 -- who pressed Draft, used the Playground or tested the key
    input_tokens        bigint       NOT NULL DEFAULT 0,      -- without the cached ones
    output_tokens       bigint       NOT NULL DEFAULT 0,
    cache_write_tokens  bigint       NOT NULL DEFAULT 0,
    cache_read_tokens   bigint       NOT NULL DEFAULT 0,
    latency_ms          int          NOT NULL,
    created_at          timestamptz  NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS ix_ai_usage_log_created ON ai_usage_log (created_at);

-- What the hospital tells the agent: documents, for every branch or for one
CREATE TABLE IF NOT EXISTS ai_knowledge_doc (
    id          uuid         PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id   varchar(100) NOT NULL,
    branch_id   uuid         REFERENCES branch(id),           -- NULL = every branch
    title       text         NOT NULL CONSTRAINT ai_knowledge_doc_title_check CHECK (char_length(title) <= 200),
    content     text         NOT NULL CONSTRAINT ai_knowledge_doc_content_check CHECK (char_length(content) <= 50000),
    created_by  uuid         NOT NULL,
    created_at  timestamptz  NOT NULL DEFAULT now(),
    updated_by  uuid         NOT NULL,
    updated_at  timestamptz  NOT NULL DEFAULT now()
);

-- The documents cut into pieces of about 800 characters, each starting with its title. Saving a document makes them again.
CREATE TABLE IF NOT EXISTS ai_knowledge_chunk (
    id           uuid        PRIMARY KEY DEFAULT gen_random_uuid(),
    doc_id       uuid        NOT NULL REFERENCES ai_knowledge_doc(id) ON DELETE CASCADE,
    branch_id    uuid,                                        -- copied from the document, so the search needs no join
    chunk_index  int         NOT NULL,
    content      text        NOT NULL,
    fts          tsvector    GENERATED ALWAYS AS (to_tsvector('simple', content)) STORED
);
CREATE INDEX IF NOT EXISTS ix_ai_knowledge_chunk_doc ON ai_knowledge_chunk (doc_id);
CREATE INDEX IF NOT EXISTS ix_ai_knowledge_chunk_fts ON ai_knowledge_chunk USING gin (fts);

-- AI agents, phase 4 (docs/plans/21-ai-agents.md): the agent answers a waiting lead
ALTER TABLE conversations ADD COLUMN IF NOT EXISTS ai_paused boolean NOT NULL DEFAULT false;            -- the agent writes nothing here
ALTER TABLE conversations ADD COLUMN IF NOT EXISTS ai_paused_reason text;                               -- HANDOFF: the agent gave it to a person; MANAGER: a manager paused it
ALTER TABLE conversations ADD COLUMN IF NOT EXISTS ai_handoff_reason text;                              -- a code, never a patient's words; the web app has the sentence
ALTER TABLE conversations ADD COLUMN IF NOT EXISTS ai_reply_count int NOT NULL DEFAULT 0;               -- the agent's replies since a new lead or a person's message
ALTER TABLE conversations ADD COLUMN IF NOT EXISTS ai_answered_message_id uuid;                         -- the last message it answered: a repeated job never answers twice
ALTER TABLE conversations ADD COLUMN IF NOT EXISTS ai_offer_doctor_id uuid;                          -- a time the agent offered and may book when the customer agrees (docs/plans/21-ai-agents.md, booking)
ALTER TABLE conversations ADD COLUMN IF NOT EXISTS ai_offer_start_at timestamptz;
ALTER TABLE conversations ADD COLUMN IF NOT EXISTS ai_offer_expires_at timestamptz;
ALTER TABLE conversations DROP CONSTRAINT IF EXISTS conversations_ai_paused_reason_check;
ALTER TABLE conversations ADD CONSTRAINT conversations_ai_paused_reason_check CHECK (ai_paused_reason IN ('HANDOFF', 'MANAGER'));
ALTER TABLE messages ADD COLUMN IF NOT EXISTS ai_generated boolean NOT NULL DEFAULT false;              -- the agent sent it on its own
ALTER TABLE alert DROP CONSTRAINT IF EXISTS alert_type_check;
ALTER TABLE alert ADD CONSTRAINT alert_type_check CHECK (type IN ('QUEUE_WAIT', 'ESCALATION', 'INTEGRATION_ERROR', 'AI_EMERGENCY', 'AI_LIMIT'));

-- The numbers a rep answers: a lead goes to the reps of the number it came in on (docs/plans/35-number-routing.md).
-- A number with no active rep here is open to every rep. Removing a number from Settings removes its rows.
CREATE TABLE IF NOT EXISTS rep_number (
    user_id          uuid         NOT NULL REFERENCES common.users(id),
    phone_number_id  text         REFERENCES whatsapp_config(phone_number_id) ON DELETE CASCADE,
    exophone         text         REFERENCES exotel_config(exophone) ON DELETE CASCADE,
    tenant_id        varchar(100) NOT NULL,
    CONSTRAINT ck_rep_number_one CHECK (num_nonnulls(phone_number_id, exophone) = 1)
);
CREATE UNIQUE INDEX IF NOT EXISTS ux_rep_number_whatsapp ON rep_number(phone_number_id, user_id) WHERE phone_number_id IS NOT NULL;
CREATE UNIQUE INDEX IF NOT EXISTS ux_rep_number_exophone ON rep_number(exophone, user_id) WHERE exophone IS NOT NULL;
CREATE INDEX IF NOT EXISTS ix_rep_number_user ON rep_number(user_id);
