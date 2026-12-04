// Copyright IBM Corp. 2014, 2026
// SPDX-License-Identifier: MPL-2.0

package pubsub_test

import (
	"fmt"
	"strings"
	"testing"

	"github.com/hashicorp/terraform-plugin-sdk/v2/helper/schema"
	"github.com/hashicorp/terraform-plugin-testing/helper/resource"
	"github.com/hashicorp/terraform-plugin-testing/plancheck"
	"github.com/hashicorp/terraform-provider-google/google/acctest"
	"github.com/hashicorp/terraform-provider-google/google/envvar"
	"github.com/hashicorp/terraform-provider-google/google/services/pubsub"
	transport_tpg "github.com/hashicorp/terraform-provider-google/google/transport"
)

func TestPubsubSubscriptionIdParseFunc(t *testing.T) {
	tests := []struct {
		name            string
		id              string
		providerProject string
		initialProject  string
		wantProject     string
		wantErr         bool
	}{
		{
			name:        "full ID without provider project",
			id:          "projects/subscription-project/subscriptions/my-subscription",
			wantProject: "subscription-project",
		},
		{
			name:            "full ID takes precedence over provider project",
			id:              "projects/subscription-project/subscriptions/my-subscription",
			providerProject: "default-project",
			wantProject:     "subscription-project",
		},
		{
			name:            "full ID takes precedence over existing project",
			id:              "projects/subscription-project/subscriptions/my-subscription",
			initialProject:  "other-project",
			providerProject: "default-project",
			wantProject:     "subscription-project",
		},
		{
			name:            "short ID uses provider project",
			id:              "my-subscription",
			providerProject: "default-project",
			wantProject:     "default-project",
		},
		{
			name:           "short ID uses existing project",
			id:             "my-subscription",
			initialProject: "subscription-project",
			wantProject:    "subscription-project",
		},
		{
			name:    "short ID without project fails",
			id:      "my-subscription",
			wantErr: true,
		},
	}

	for _, tc := range tests {
		t.Run(tc.name, func(t *testing.T) {
			d := schema.TestResourceDataRaw(t, pubsub.IamPubsubSubscriptionSchema, map[string]any{
				"project": tc.initialProject,
			})
			d.SetId(tc.id)

			err := pubsub.PubsubSubscriptionIdParseFunc(d, &transport_tpg.Config{Project: tc.providerProject})
			if tc.wantErr {
				if err == nil {
					t.Fatal("expected an error when no project is available")
				}
				return
			}
			if err != nil {
				t.Fatalf("parse import ID: %v", err)
			}
			if got := d.Get("project"); got != tc.wantProject {
				t.Errorf("project = %v, want %q", got, tc.wantProject)
			}
			if got := d.Get("subscription"); got != tc.id {
				t.Errorf("subscription = %v, want %q", got, tc.id)
			}
			if got := d.Id(); got != tc.id {
				t.Errorf("ID = %q, want %q", got, tc.id)
			}
		})
	}
}

func TestAccPubsubSubscriptionIamMemberImportExplicitProject(t *testing.T) {
	t.Parallel()

	topic := "tf-test-topic-iam-" + acctest.RandString(t, 10)
	subscription := "tf-test-sub-iam-" + acctest.RandString(t, 10)
	account := "tf-test-iam-" + acctest.RandString(t, 10)
	project := envvar.GetTestProjectFromEnv()
	accountEmail := fmt.Sprintf("%s@%s.iam.gserviceaccount.com", account, project)
	config := strings.Replace(
		testAccPubsubSubscriptionIamMember_basic(subscription, topic, account),
		`resource "google_pubsub_subscription_iam_member" "foo" {`,
		fmt.Sprintf("resource \"google_pubsub_subscription_iam_member\" \"foo\" {\n  project = %q", project),
		1,
	)

	acctest.VcrTest(t, resource.TestCase{
		PreCheck:                 func() { acctest.AccTestPreCheck(t) },
		ProtoV5ProviderFactories: acctest.ProtoV5ProviderFactories(t),
		Steps: []resource.TestStep{
			{Config: config},
			{
				ResourceName:      "google_pubsub_subscription_iam_member.foo",
				ImportState:       true,
				ImportStateKind:   resource.ImportBlockWithID,
				ImportStateId:     fmt.Sprintf("%s roles/pubsub.subscriber serviceAccount:%s", pubsub.GetComputedSubscriptionName(project, subscription), accountEmail),
				ImportStateVerify: true,
				ImportPlanChecks: resource.ImportPlanChecks{
					PreApply: []plancheck.PlanCheck{
						plancheck.ExpectResourceAction("google_pubsub_subscription_iam_member.foo", plancheck.ResourceActionNoop),
					},
				},
			},
		},
	})
}
