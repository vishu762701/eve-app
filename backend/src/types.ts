// ============================================================================
// Types & Interfaces for Cloudflare Worker API
// ============================================================================

export interface Env {
  DB: D1Database;
  EMOJI_BUCKET?: R2Bucket;
  FIREBASE_PROJECT_ID: string;
  DIAGNOSTIC_KEY?: string;           // Cloudflare secret or environment variable
  EVE_MCP_SECRET?: string;           // Dedicated Cloudflare secret for /mcp remote MCP server
  FIREBASE_WEB_API_KEY?: string;     // Optional Firebase Web API key for /oauth/authorize sign-in UI
  MCP_OAUTH_CSRF_SECRET?: string;    // Optional dedicated HMAC secret for OAuth consent CSRF tokens
  PREMIUM_WEBHOOK_SECRET?: string;   // Cloudflare Worker secret; required to accept legacy webhooks
  PREMIUM_SANDBOX_ENABLED?: string; // Explicit "true" only on isolated admin test environments
  PREMIUM_CHECKOUT_MODE?: string;    // Optional override ("play_billing" default | "legacy_upi")
  GOOGLE_PLAY_SERVICE_ACCOUNT_JSON?: string; // Google Play Developer API service account JSON
  GOOGLE_PLAY_PACKAGE_NAME?: string; // Android package name (default: com.eve.app)
  GOOGLE_PLAY_RTDN_TOKEN?: string;   // Shared Pub/Sub push verification token for Play RTDN
  TELEGRAM_BOT_TOKEN?: string;      // Cloudflare Worker secret for Telegram Media Vault & emoji import
  TELEGRAM_MEDIA_CHANNEL_ID?: string; // Cloudflare Worker secret: private Telegram storage channel ID
  TELEGRAM_OWNER_ID?: string;        // Comma-separated Telegram numeric user IDs allowed to control Bot/Mini App
  TELEGRAM_WEBHOOK_SECRET?: string;  // X-Telegram-Bot-Api-Secret-Token verification secret
  TELEGRAM_AUTH_BOT_USERNAME?: string; // Public @username of bot used for Telegram WebApp initData student proof
  TELEGRAM_AUTH_WEBAPP_URL?: string; // Public HTTPS URL registered with BotFather for student proof WebApp context
  STUDENT_JWT_SECRET?: string;       // Dedicated >=32-char secret for Worker-signed HS256 v2 student JWTs (no fallback)
  OWNER_EMAILS?: string;             // Comma-separated Owner email addresses (Worker secret/var)
  FCM_SERVICE_ACCOUNT_JSON?: string; // Optional Firebase Service Account JSON for FCM HTTP v1 push
  // Disabled unless operators independently confirm an eligible, nonbilling
  // project and approve the exact public PDF digest for external processing.
  GEMINI_OFFICIAL_VISUAL_FREE_ENABLED?: string;
  GEMINI_OFFICIAL_VISUAL_FREE_KEY_SLOT?: string;
  GEMINI_OFFICIAL_VISUAL_PUBLIC_DIGESTS?: string;
  GEMINI_API_KEY?: string;           // Legacy optional fallback Worker secret (never exposed to Android)
  GEMINI_API_KEY_1?: string;         // Primary Admin AI Copilot Gemini key slot (priority 1)
  GEMINI_API_KEY_2?: string;         // Admin AI Copilot Gemini key slot (priority 2)
  GEMINI_API_KEY_3?: string;         // Admin AI Copilot Gemini key slot (priority 3)
  GEMINI_API_KEY_4?: string;         // Admin AI Copilot Gemini key slot (priority 4)
  GEMINI_MODEL?: string;             // Optional Gemini model override (prepended to highest-free-model ladder)
  GEMINI_DAILY_CAP?: string;         // Optional global daily Admin AI Copilot call cap (default: 150)
  GEMINI_PAID_EVIDENCE_ENABLED?: string; // Explicit "true" required for extra paid vision PDF calls (default: disabled)
  GEMINI_EVIDENCE_MAX_PAGES?: string;    // Max pages per cold vision evidence extraction (default: 12)
  GEMINI_EVIDENCE_MAX_TOKENS?: string;   // Max output/input token budget per cold call (default: 8192)
  GEMINI_EVIDENCE_DAILY_SPEND_CAP_USD?: string; // Hard daily spend limit for evidence extraction (default: 0)
  // Optional server-only Tavily official discovery keys (strictly ₹0 free-tier, never exposed to Android/logs)
  TAVILY_API_KEY?: string;
  TAVILY_API_KEY_1?: string;
  TAVILY_API_KEY_2?: string;
  TAVILY_MONTHLY_CAP?: string;           // Global monthly ceiling (default: 900)
  TAVILY_DAILY_PER_ADMIN_CAP?: string;   // Per-admin daily ceiling (default: 50)
  CF_VERSION_METADATA?: { id?: string; tag?: string; timestamp?: string };
  APP_VERSION?: string;
}

export interface AuthUser {
  uid: string;
  email: string;
  displayName: string;
  isAdmin: boolean;
  emailVerified?: boolean;
  tokenType?: "firebase" | "worker_student" | "telegram_owner_miniapp";
  telegramUserId?: string;
}

export interface ApiResponse<T = any> {
  success: boolean;
  data?: T;
  error?: string;
  message?: string;
}

export interface ExamRow {
  id: string;
  exam_name: string;
  time_limit_minutes: number;
  category: string;
  syllabus: string;
  question_count: number;
  custom_prompt_notes: string;
  auto_generation_enabled: number;
  auto_gen_time: string;
  auto_gen_count?: number;
  timezone: string;
  test_number: string;
  syllabus_url: string;
  syllabus_file_name: string;
  generation_prompt: string;
  image_url: string;
  last_generated_date: string;
  last_generation_status: string;
  last_generation_error: string;
  last_generation_time: number;
  generating_lock_until: number;
  negative_marking_text: string;
  negative_marking_value: number;
  parent_exam_id?: string;
  publish_mode?: string;
  cutoffs_json?: string;
  leaderboard_theme?: string | null;
  avatar_url?: string;
  avatar_emoji?: string;
  avatar_color?: number | null;
  ai_prompt?: string;
  ai_language?: string;
  ai_difficulty?: string;
  display_order?: number;
  syllabus_size_bytes?: number;
  syllabus_uploaded_at?: number;
  easy_every_n_tests?: number;
  syllabus_outline?: string;
  topic_auto_gen_enabled?: number;
  topic_questions_per_test?: number;
  topic_target_sets_per_topic?: number;
  topic_daily_count?: number;
  last_full_generated_date?: string;
  last_topic_generated_date?: string;
  last_manual_generated_at?: number;
  topic_test_counter?: number;
  consecutive_gen_failures?: number;
  next_retry_after?: number;
  topic_consecutive_gen_failures?: number;
  topic_next_retry_after?: number;
  official_syllabus_url?: string;
  syllabus_hash?: string;
  syllabus_checked_at?: number;
  access_rule?: string;
  free_mock_limit?: number;
  target_exam_date?: string;
  enable_full_tests?: number;
  enable_topic_tests?: number;
  enable_pyq_tests?: number;
  enable_leaderboard?: number;
  cutoff_mode?: string;
  official_cutoff_year?: number;
  auto_cutoff_min_sample?: number;
  deleted_at?: number;
  marking_rules_json?: string;
  sections_json?: string;
  official_cutoffs_json?: string;
}

export interface ExamTopicRow {
  id: string;
  exam_id: string;
  title: string;
  unit_name?: string;
  syllabus_weight?: number;
  sort_order?: number;
  is_active?: number;
  difficulty_override?: string;
  last_generated_at?: number;
  subtopics_json?: string;
  weight_source?: string;
  pyq_years_used?: string;
  recommended_questions?: number;
  created_at?: string;
  updated_at?: string;
}

export interface QuestionRow {
  id: string;
  exam_id: string;
  question_text: string;
  option_a: string;
  option_b: string;
  option_c: string;
  option_d: string;
  correct_answer: string;
  explanation: string;
  topic: string;
  is_pyq: number;
  pyq_year: number;
  pyq_paper: string;
  question_text_hi: string;
  option_a_hi: string;
  option_b_hi: string;
  option_c_hi: string;
  option_d_hi: string;
  explanation_hi: string;
  topic_id?: string | null;
  question_fingerprint?: string;
  concept_key?: string;
  depth_level?: string;
  duplicate_of_id?: string | null;
  similarity_score?: number;
}

export interface AttemptRow {
  id: string;
  user_id: string;
  display_name: string;
  exam_id: string;
  exam_name: string;
  category: string;
  score: number;
  total: number;
  correct: number;
  wrong: number;
  unattempted: number;
  timestamp: number;
  time_taken_seconds?: number;
  client_attempt_id?: string;
  counted?: number;
  marking_rules_snapshot_json?: string;
  blank_penalty_total?: number;
  unmarked_count?: number;
  disqualified_blank_rule?: number;
}

export interface AttemptAnswerRow {
  id: string;
  attempt_id: string;
  question_id: string;
  question_number: number;
  question_text: string;
  selected: string;
  selected_text: string;
  correct: string;
  correct_text: string;
  explanation: string;
  is_bookmarked: number;
  topic: string;
  question_text_hi: string;
  selected_text_hi: string;
  correct_text_hi: string;
  explanation_hi: string;
  time_taken_seconds?: number;
}

export interface LeaderboardRow {
  id: string;
  user_id: string;
  exam_id: string;
  exam_name: string;
  category: string;
  display_name: string;
  score: number;
  total: number;
  timestamp: number;
  time_taken_seconds?: number;
}

export interface OverallLeaderboardRow {
  user_id: string;
  display_name: string;
  score: number;
  total_score: number;
  total: number;
  tests_taken: number;
  total_correct: number;
  accuracy: number;
  timestamp: number;
}

export interface NotificationRow {
  id: string;
  title: string;
  message: string;
  sent_at: number;
  sent_by: string;
  type: string;
  target_category?: string;
  sticker_doc_id?: string | null;
  sticker_access_hash?: string | null;
  sticker_dc_id?: number | null;
  sticker_emoji?: string | null;
  sticker_set_id?: string | null;
  sticker_set_access_hash?: string | null;
  sticker_mime_type?: string | null;
  image_url?: string | null;
  media_key?: string | null;
  is_pinned?: number | null;
  is_silent?: number | null;
  pinned_until?: number | null;
  room_msg_id?: number | null;
  target_exam_id?: string | null;
}

export interface FeedbackMessageRow {
  id: string;
  message: string;
  user_id: string;
  user_name: string;
  user_email: string;
  timestamp: number;
  read: number;
  post_id: string | null;
  post_title: string | null;
}

export interface FeedbackPostRow {
  id: string;
  title: string;
  message: string;
  author_id: string;
  author_email: string;
  timestamp: number;
}

export interface FeedbackReplyRow {
  id: string;
  post_id: string;
  user_id: string;
  name: string;
  email: string;
  text: string;
  timestamp: number;
  read: number;
}

export interface HomeBannerRow {
  id: string;
  image_url: string;
  storage_path: string;
  order_index: number;
  uploaded_at: number;
  uploaded_by: string;
  active: number;
  link_url?: string | null;
  link_label?: string | null;
  media_type?: string | null;
  placement?: string | null;
  target_exam_id?: string | null;
  content_kind?: string | null;
  size_preset?: string | null;
  custom_height_dp?: number | null;
  link_display_mode?: string | null;
  action_type?: string | null;
  action_target?: string | null;
  sticker_descriptor?: string | null;
  wish_title?: string | null;
  wish_subtitle?: string | null;
  wish_bg_colors?: string | null;
  hide_close_button?: number | null;
  auto_dismiss_seconds?: number | null;
  target_at?: number | null;
  timezone?: string | null;
  countdown_expired_mode?: string | null;
  countdown_expired_text?: string | null;
  max_impressions_per_device?: number | null;
  frequency_window?: string | null;
  cap_version?: number | null;
  starts_at?: number | null;
  ends_at?: number | null;
  status?: string | null;
  poster_url?: string | null;
  poster_storage_path?: string | null;
  fallback_media_url?: string | null;
  content_description?: string | null;
  deleted_at?: number | null;
  updated_at?: number | null;
  target_tier?: string | null;
}

export interface PollRow {
  id: string;
  question: string;
  options_json: string;
  created_at: number;
  ends_at: number;
  active: number;
  created_by: string;
  is_quiz?: number | null;
  correct_option_index?: number | null;
  explanation?: string | null;
  room_msg_id?: number | null;
  target_category?: string | null;
  target_exam_id?: string | null;
  is_silent?: number | null;
}

export interface GeneratedTestRow {
  id: string;
  exam_id: string;
  exam_name: string;
  test_number: string;
  title: string;
  generated_at: number;
  status: string;
  question_count: number;
  syllabus_used: string;
  prompt_used: string;
  questions_json: string;
  available_from?: number;
  avatar_url?: string;
  avatar_emoji?: string;
  avatar_color?: number | null;
  ai_provider?: string;
  ai_model?: string;
  topic_id?: string | null;
  test_kind?: string;
  cycle_tag?: string;
  review_status?: string;
  review_note?: string;
  time_limit_minutes?: number;
  marking_rules_json?: string;
  difficulty?: string;
  difficulty_mode?: string;
  generation_run_id?: string;
  prompt_fingerprint?: string;
  validation_status?: string;
  validation_report_json?: string;
}

export interface AttemptSessionRow {
  id: string;
  user_id: string;
  exam_key: string;
  started_at: number;
  time_limit_seconds: number;
  accumulated_active_seconds?: number;
  status?: string;
  last_resumed_at?: number;
  questions_json?: string;
  negative_marking_value?: number | null;
  session_instance_id?: string;
  marking_rules_snapshot_json?: string;
}

export interface AppContentRow {
  id: string;
  title: string;
  body: string;
  updated_at: number;
  updated_by: string;
  support_email: string;
  phone: string;
  website: string;
  address: string;
}

export interface UserRow {
  id: string;
  eve_id?: string;
  email: string;
  display_name: string;
  dob: string;
  category: string;
  created_at: number;
  last_active: number;
  last_updated: number;
  fcm_token: string;
  username?: string | null;
  phone?: string | null;
  phone_digits?: string | null;
  pwd?: number | null;
  photo_url?: string | null;
  app_version?: string | null;
  admin_note?: string | null;
  suspension_reason?: string | null;
  fcm_token_updated_at?: number;
  fcm_last_accepted_at?: number;
  fcm_last_error?: string | null;
  fcm_token_invalid?: number;
  bio?: string | null;
  telegram_user_id?: string | null;
  telegram_username?: string | null;
}

export interface PremiumConfigRow {
  id: string;
  is_enabled: number;
  plan_name: string;
  price_inr: number;
  currency: string;
  duration_days: number;
  is_lifetime: number;
  description: string;
  benefits_json: string;
  qr_enabled: number;
  upi_enabled: number;
  session_expiry_minutes: number;
  merchant_vpa: string;
  merchant_name: string;
  webhook_secret: string;
  updated_at: number;
  updated_by: string;
}

export interface PremiumOrderRow {
  id: string;
  user_id: string;
  user_email: string;
  plan_id: string;
  plan_name: string;
  amount: number;
  currency: string;
  duration_days: number;
  is_lifetime: number;
  payment_method: string;
  provider_order_id: string;
  provider_payment_id: string;
  status: string;
  created_at: number;
  expires_at: number;
  paid_at: number;
  metadata_json: string;
  amount_paise?: number;
  original_amount_paise?: number;
  discount_paise?: number;
  coupon_code?: string;
  plan_snapshot_json?: string;
  google_play_product_id?: string;
  purchase_token_hash?: string;
  provider_event_id?: string;
  is_test?: number;
}

export interface PremiumEntitlementRow {
  user_id: string;
  plan_id: string;
  plan_name: string;
  payment_order_id: string;
  payment_provider_id: string;
  activated_at: number;
  expires_at: number | null;
  is_lifetime: number;
  status: string;
  source: string;
  created_at: number;
  updated_at: number;
}

export interface PremiumPlanRow {
  id: string;
  slug: string;
  name: string;
  description: string;
  price_paise: number;
  compare_at_price_paise: number | null;
  price_inr: number;
  currency: string;
  duration_days: number;
  is_lifetime: number;
  valid_until: number | null;
  scope_type: "GLOBAL" | "EXAM";
  scope_exam_id: string;
  google_play_product_id: string;
  google_play_base_plan_id: string;
  badge_text: string;
  benefits_json: string;
  sort_order: number;
  is_active: number;
  is_archived: number;
  created_at: number;
  updated_at: number;
}

export interface PremiumEntitlementGrantRow {
  id: string;
  user_id: string;
  plan_id: string;
  plan_name: string;
  scope_type: "GLOBAL" | "EXAM";
  scope_exam_id: string;
  starts_at: number;
  expires_at: number | null;
  is_lifetime: number;
  status: "ACTIVE" | "EXPIRED" | "REVOKED" | "REFUNDED";
  source: string;
  order_id: string;
  purchase_token_hash: string;
  created_at: number;
  updated_at: number;
}

export interface PremiumSettlementRow {
  id: string;
  order_id: string;
  provider: "PLAY_BILLING" | "ADMIN_GRANT" | "LEGACY_WEBHOOK";
  provider_payment_id: string;
  purchase_token_hash: string;
  settled_at: number;
  settled_by: string;
}

export interface PremiumPaymentEventRow {
  id: string;
  order_id: string;
  provider: string;
  provider_event_id: string;
  event_type: string;
  status_from: string;
  status_to: string;
  payload_json: string;
  created_at: number;
}

export interface PremiumCouponRow {
  id: string;
  code: string;
  description: string;
  discount_type: "PERCENT" | "FLAT_PAISE";
  discount_value: number;
  max_discount_paise: number | null;
  min_order_paise: number;
  plan_ids_json: string;
  starts_at: number;
  expires_at: number | null;
  max_uses: number | null;
  per_user_limit: number;
  used_count: number;
  is_active: number;
  is_archived: number;
  created_at: number;
  updated_at: number;
  created_by: string;
}

export interface PremiumCouponRedemptionRow {
  id: string;
  coupon_id: string;
  coupon_code: string;
  user_id: string;
  order_id: string;
  status: "RESERVED" | "REDEEMED" | "RELEASED" | "EXPIRED";
  discount_paise: number;
  reserved_at: number;
  expires_at: number;
  redeemed_at: number | null;
  released_at: number | null;
}

export interface PremiumGatesRow {
  id: string;
  free_attempts_per_test: number;
  lock_topic_tests: number;
  lock_pyq_tests: number;
  lock_explanations: number;
  lock_rank_analytics: number;
  lock_cutoff_analytics: number;
  updated_at: number;
  updated_by: string;
}

export interface QuestionReportRow {
  id: string;
  question_id: string;
  exam_id: string;
  exam_name: string;
  question_text: string;
  reason: string;
  comment: string | null;
  student_id: string;
  student_email: string;
  timestamp: number;
  status: string;
  report_type: string;
  report_cycle_id?: number;
  dismiss_reason?: string;
  resolution_note?: string;
  resolved_by?: string;
  resolved_at?: number | null;
  admin_reply?: string;
  updated_at?: number;
}

export interface AdminAuditLogRow {
  id: string;
  action_type: string;
  description: string;
  admin_email: string;
  timestamp: number;
  actor_uid?: string | null;
  target_type?: string | null;
  target_id?: string | null;
  metadata?: string | null;
  source?: string | null;
}

export interface EmojiPackRow {
  id: string;
  name: string;
  title: string;
  source: string; // 'telegram' | 'noto' | 'telegram-ui' | 'upload'
  license_attribution?: string;
  enabled: number;
  created_at: number;
  created_by?: string;
  pack_type?: string; // 'emoji' | 'sticker'
  description?: string;
  category?: string;
  featured?: number;
  thumbnail_key?: string;
  version?: number;
  creator_attribution?: string;
  rights_status?: string; // 'approved' | 'limited_external' | 'pending_review' | 'rejected'
  license_evidence?: string;
  publication_status?: string; // 'draft' | 'published' | 'unpublished'
  access_tier?: string; // 'free' | 'premium'
  import_status?: string;
  import_expected_count?: number;
  import_failed_count?: number;
  import_error_summary?: string;
  updated_at?: number;
}

export interface EmojiItemRow {
  id: string;
  pack_id: string;
  alt_emoji: string;
  kind: string; // 'lottie' | 'static' | 'video'
  storage_key: string;
  thumbnail_key?: string;
  byte_size: number;
  sha256?: string;
  enabled: number;
  premium_origin: number;
  telegram_custom_emoji_id?: string;
  source: string;
  pack_name?: string;
  uploader?: string;
  created_at: number;
  item_index?: number;
  file_format?: string; // 'lottie' | 'tgs' | 'webm' | 'webp' | 'png'
  mime_type?: string;
  is_animated?: number;
  is_video?: number;
  thumbnail_sha256?: string;
  external_reference?: string;
  updated_at?: number;
}

export interface EmojiPlacementPublic {
  id: string;
  url: string;
  kind: string;
  alt: string;
}

export interface EveRoomRow {
  id: string;
  slug: string;
  room_type: string;
  title: string;
  description: string;
  avatar_url: string;
  avatar_emoji: string;
  pinned_msg_id: number;
  pinned_until?: number;
  settings_json: string;
  slow_mode_seconds: number;
  default_permissions_json: string;
  comments_enabled: number;
  linked_discussion_room_id: string;
  created_at: number;
  updated_at: number;
}

export interface EveRoomMessageRow {
  id: number;
  room_id: string;
  sender_uid: string;
  sender_name: string;
  text: string;
  entities_json: string;
  reply_to_msg_id: number;
  media_type: string;
  media_url: string;
  media_meta_json: string;
  poll_json: string;
  views_count: number;
  is_silent: number;
  scheduled_at: number;
  status: string;
  edited_at: number;
  grouped_id: number;
  thread_top_msg_id: number;
  created_at: number;
  target_category?: string;
  target_exam_id?: string;
  legacy_broadcast_id?: string;
  legacy_poll_id?: string;
}

export interface EveRoomMemberRow {
  room_id: string;
  user_id: string;
  display_name: string;
  role: string;
  permissions_json: string;
  muted_until: number;
  last_sent_at: number;
  joined_at: number;
}

export interface EveRoomInviteRow {
  code: string;
  room_id: string;
  created_by_uid: string;
  title: string;
  expires_at: number;
  usage_limit: number;
  usage_count: number;
  revoked: number;
  created_at: number;
}

export interface EveRoomAdminLogRow {
  id: number;
  room_id: string;
  actor_uid: string;
  actor_name: string;
  action: string;
  target_user_id: string;
  target_msg_id: number;
  details_json: string;
  created_at: number;
}

export interface EveRoomEventRow {
  id: number;
  room_id: string;
  event_type: string;
  msg_id: number;
  payload_json: string;
  created_at: number;
}

