# Uses invented answers from AWS. Nothing is created, and no account is needed.
mock_provider "aws" {
  mock_data "aws_availability_zones" {
    defaults = {
      names = ["zone-a", "zone-b", "zone-c", "zone-d"]
    }
  }
  mock_resource "aws_iam_role" {
    defaults = {
      arn = "arn:aws:iam::123456789012:role/invented"
    }
  }
  mock_resource "aws_eks_cluster" {
    defaults = {
      vpc_config = { cluster_security_group_id = "sg-cluster" }
    }
  }
  mock_resource "aws_db_instance" {
    defaults = {
      endpoint           = "database.example.com:5432"
      master_user_secret = [{ secret_arn = "arn:aws:secretsmanager:invented" }]
    }
  }
}

variables {
  administrator_addresses = ["203.0.113.7/32"]
  administrators          = ["arn:aws:iam::123456789012:role/administrator"]
  redis_password          = "only-for-this-test-only-for-this-test"
}

run "the_data_is_protected" {
  assert {
    condition     = !aws_db_instance.main.publicly_accessible && aws_db_instance.main.storage_encrypted
    error_message = "The database must be private and encrypted."
  }
  assert {
    condition     = aws_db_instance.main.multi_az && aws_db_instance.main.deletion_protection && !aws_db_instance.main.skip_final_snapshot && aws_db_instance.main.backup_retention_period >= 14
    error_message = "The database must survive a broken zone and a mistake."
  }
  assert {
    condition     = tobool(aws_elasticache_replication_group.main.at_rest_encryption_enabled) && aws_elasticache_replication_group.main.transit_encryption_enabled && aws_elasticache_replication_group.main.automatic_failover_enabled
    error_message = "Redis must be encrypted and have a copy that takes over."
  }
  assert {
    condition     = alltrue([for rule in aws_vpc_security_group_ingress_rule.from_cluster : rule.referenced_security_group_id == "sg-cluster" && rule.cidr_ipv4 == null && rule.from_port == rule.to_port])
    error_message = "Only the cluster may connect to the data, and only to one port."
  }
}

run "the_data_has_no_way_to_the_internet" {
  assert {
    condition     = length(aws_route_table.data.route) == 0
    error_message = "The networks of the database and Redis must not have a route outside."
  }
  assert {
    condition     = toset(aws_db_subnet_group.main.subnet_ids) == toset(aws_subnet.data[*].id) && toset(aws_elasticache_subnet_group.main.subnet_ids) == toset(aws_subnet.data[*].id)
    error_message = "The database and Redis must be in the networks without a route."
  }
}

run "networks_do_not_overlap_and_use_three_zones" {
  assert {
    # Cuts every network into pieces of 256 addresses: one for each small network and 16 for each large one.
    # When two networks overlap, they share a piece, and there are fewer different ones.
    condition = length(distinct(flatten([
      for network in concat(aws_subnet.public[*].cidr_block, aws_subnet.private[*].cidr_block, aws_subnet.data[*].cidr_block) :
      [for i in range(pow(2, 24 - tonumber(split("/", network)[1]))) : cidrsubnet(network, 24 - tonumber(split("/", network)[1]), i)]
    ]))) == 6 * 1 + 3 * 16
    error_message = "Two networks share addresses."
  }
  assert {
    condition     = toset(aws_subnet.private[*].availability_zone) == toset(["zone-a", "zone-b", "zone-c"])
    error_message = "The services must be spread over three zones."
  }
}

run "the_cluster_does_what_the_chart_expects" {
  assert {
    condition     = jsondecode(aws_eks_addon.main["vpc-cni"].configuration_values).enableNetworkPolicy == "true"
    error_message = "Without this, network policies do nothing."
  }
  assert {
    condition     = contains(keys(aws_eks_addon.main), "metrics-server")
    error_message = "The autoscaler needs the metrics server."
  }
  assert {
    condition     = output.database_urls["ledger-api"] == "jdbc:postgresql://database.example.com:5432/ledger?sslmode=require"
    error_message = "The chart needs an address with the name of the database and with encryption."
  }
}

run "kubectl_is_not_open_to_everybody" {
  command = plan
  variables {
    administrator_addresses = ["0.0.0.0/0"]
  }
  expect_failures = [var.administrator_addresses]
}

run "a_short_redis_password_is_refused" {
  command = plan
  variables {
    redis_password = "short"
  }
  expect_failures = [var.redis_password]
}
