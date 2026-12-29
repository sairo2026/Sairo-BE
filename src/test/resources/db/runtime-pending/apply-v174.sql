BEGIN;
REVOKE ALL ON TABLE
    public.ad_contact, public.ad_channel, public.property_ad_profile, public.ad_posting,
    public.ad_posting_event, public.ad_inflow, public.ad_channel_month
FROM PUBLIC, sairo_member_runtime, sairo_operator_runtime;
GRANT SELECT, INSERT, UPDATE ON TABLE
    public.ad_contact, public.ad_channel, public.property_ad_profile, public.ad_posting,
    public.ad_channel_month
TO sairo_member_runtime;
GRANT SELECT, INSERT ON TABLE public.ad_posting_event TO sairo_member_runtime;
GRANT SELECT, INSERT, DELETE ON TABLE public.ad_inflow TO sairo_member_runtime;
GRANT SELECT, DELETE ON TABLE
    public.ad_contact, public.ad_channel, public.property_ad_profile
TO sairo_operator_runtime;
GRANT SELECT, UPDATE, DELETE ON TABLE public.ad_posting TO sairo_operator_runtime;
GRANT INSERT ON TABLE public.ad_posting_event TO sairo_operator_runtime;
COMMIT;
