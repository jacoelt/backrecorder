"""Compare the Play Console's subscription with distribution/subscriptions.properties.

Read-only by construction: the session below is only ever used for GET requests. Each
base plan the app buys must exist, be ACTIVE and carry an ACTIVE free-trial offer.
Exits 1 with one ::error:: line per problem.
"""
import json
import os
import pathlib
import sys

import google.auth.exceptions
import requests
from google.auth.transport.requests import AuthorizedSession
from google.oauth2 import service_account

PACKAGE = "com.backrecorderapp"
API = f"https://androidpublisher.googleapis.com/androidpublisher/v3/applications/{PACKAGE}/subscriptions"


def read_expected(path):
    values = {}
    for line in pathlib.Path(path).read_text(encoding="utf-8").splitlines():
        line = line.strip()
        if line and not line.startswith("#"):
            key, _, value = line.partition("=")
            values[key.strip()] = value.strip()
    plans = [p.strip() for p in values.get("base_plans", "").split(",") if p.strip()]
    if not values.get("product_id") or not plans:
        sys.exit(f"::error file={path}::needs product_id and base_plans")
    return values["product_id"], plans


def get(session, url, params=None):
    response = session.get(url, params=params, timeout=30)
    if response.status_code != 200:
        # Only Google's status word: Actions masks a body that shares a line with the
        # multi-line key secret, and a masked report cannot be passed to the issue job.
        try:
            reason = response.json()["error"]["status"]
        except (ValueError, KeyError, TypeError):
            reason = "no error status"
        raise LookupError(f"HTTP {response.status_code} ({reason}) for {url.removeprefix(API) or '/'}")
    return response.json()


def offers(session, product, plan):
    url = f"{API}/{product}/basePlans/{plan}/offers"
    params = {}
    while True:
        page = get(session, url, params)
        yield from page.get("subscriptionOffers", [])
        if not page.get("nextPageToken"):
            return
        params = {"pageToken": page["nextPageToken"]}


# A phase's regional and other-regions config sets one of price, relativeDiscount,
# absoluteDiscount or free (SubscriptionOfferPhase in the Play Developer API).
def is_free_trial(offer):
    for phase in offer.get("phases", []):
        if "free" in phase.get("otherRegionsConfig", {}):
            return True
        if any("free" in region for region in phase.get("regionalConfigs", [])):
            return True
    return False


def check(session, product, plans):
    problems = []
    try:
        subscription = get(session, f"{API}/{product}")
    except LookupError as e:
        return [f"subscription '{product}' could not be read: {e}"]
    base_plans = {bp.get("basePlanId"): bp for bp in subscription.get("basePlans", [])}
    print(f"{product}: base plans in the Console: {', '.join(sorted(base_plans)) or 'none'}")
    for plan in plans:
        base_plan = base_plans.get(plan)
        if base_plan is None:
            problems.append(f"base plan '{plan}' is missing from '{product}'")
            continue
        state = base_plan.get("state")
        if state != "ACTIVE":
            problems.append(f"base plan '{plan}' is {state}, not ACTIVE")
        try:
            trials = [o for o in offers(session, product, plan) if o.get("state") == "ACTIVE" and is_free_trial(o)]
        except LookupError as e:
            problems.append(f"offers of base plan '{plan}' could not be read: {e}")
            continue
        if not trials:
            problems.append(f"base plan '{plan}' has no ACTIVE free-trial offer")
        print(f"  {plan}: {state}, trial offers: {', '.join(o.get('offerId', '?') for o in trials) or 'none'}")
    return problems


def main():
    product, plans = read_expected(sys.argv[1])
    if not os.environ.get("PLAY_SERVICE_ACCOUNT_JSON"):
        sys.exit("::error::PLAY_SERVICE_ACCOUNT_JSON is not set")
    credentials = service_account.Credentials.from_service_account_info(
        json.loads(os.environ["PLAY_SERVICE_ACCOUNT_JSON"]),
        scopes=["https://www.googleapis.com/auth/androidpublisher"],
    )
    try:
        problems = check(AuthorizedSession(credentials), product, plans)
    except LookupError as e:
        problems = [str(e)]
    except (google.auth.exceptions.GoogleAuthError, requests.RequestException, ValueError) as e:
        # The type only, for the masking reason in get().
        problems = [f"Play API call failed: {type(e).__name__}"]
    for problem in problems:
        print(f"::error::Play Console drift: {problem}")
    if problems:
        print(f"The app buys {product} with base plans {', '.join(plans)} ({sys.argv[1]}).")
        sys.exit(1)
    print("The Play Console matches what the app buys.")


main()
